#!/system/bin/sh
# 【刷新率】开机早期：关掉 ColorOS / 高通所有会自动改刷新率的机制，之后由 refresh_daemon.sh 全权控制。
# 全部只在内存里生效（bind mount 覆盖配置 + resetprop），不写系统分区；禁用或卸载模块后重启即恢复原厂。
#
# 1) /my_product/etc/oplus_vrr_config.json（ColorOS 刷新率服务配置）
#    touch_idle / hw_enable / sw_enable -> false   触摸空闲降帧（画面变化时会压到 60）
#    refreshrate_director -> false                 刷新率总调度（其中 OVFR 放视频时锁 60）
#    cvt / frtc -> false                           按内容/视频帧率自动调刷新率
#    feature_hybrid_acc -> false, feature_osync -> 0
# 2) /my_product/etc/refresh_rate_config.xml（按应用刷新率名单，2138 条）：清空 <item>，只留全局 <config>
# 3) 属性：ro.oplus.media.ovfr=false；高通 vendor.display 的三个动态帧率开关 = 0
MODDIR=${0%/*}
export PATH="/data/adb/ksu/bin:/data/adb/ap/bin:/data/adb/magisk:$PATH"
VRR=1; VOLUME_RIGHT=1; VOLUME_MARGIN_DP=4; DENSITY=420; HIDE_MOUNTS=1
SYS_APPS="com.omarea.vtools"
[ -f "$MODDIR/config.conf" ] && . "$MODDIR/config.conf"
KSU_MOUNTED=0
KSU_UMOUNT_OK=0
HLOG="$MODDIR/hide.log"
if [ "$HIDE_MOUNTS" = 1 ]; then
  if [ -x /data/adb/ksud ] && /data/adb/ksud kernel umount --help >/dev/null 2>&1; then
    KSU_UMOUNT_OK=1
    KU_ST=$(/data/adb/ksud feature get kernel_umount 2>/dev/null | grep -oE '[01]' | head -n 1)
    [ "$KU_ST" = "0" ] && /data/adb/ksud feature set kernel_umount 1 >/dev/null 2>&1
    echo "$(date '+%m-%d %H:%M:%S') 管理器=KernelSU kernel_umount=可用" > "$HLOG"
  elif [ -x /data/adb/apd ]; then
    echo "$(date '+%m-%d %H:%M:%S') 管理器=APatch（自带排除隐藏）" > "$HLOG"
  elif [ -d /data/adb/magisk ]; then
    echo "$(date '+%m-%d %H:%M:%S') 管理器=Magisk（自带挂载隐藏）" > "$HLOG"
  else
    echo "$(date '+%m-%d %H:%M:%S') 管理器=通用/旧版KSU（无 ksud kernel umount）" > "$HLOG"
  fi
fi
ksu_hide_mnt() {
  if [ "$HIDE_MOUNTS" = 1 ] && [ "$KSU_UMOUNT_OK" = 1 ]; then
    /data/adb/ksud kernel umount add -f 2 "$1" >/dev/null 2>&1
    KSU_MOUNTED=1
    echo "$(date '+%m-%d %H:%M:%S') 登记隐藏挂载：$1" >> "$HLOG"
  fi
}
ksu_finalize_hide() {
  [ "$HIDE_MOUNTS" = 1 ] || return 0
  for mp in /data/adb/modules/*/mnt; do
    [ -d "$mp" ] && ksu_hide_mnt "$mp"
  done
  [ "$KSU_MOUNTED" = 1 ] && [ "$KSU_UMOUNT_OK" = 1 ] && /data/adb/ksud kernel notify-module-mounted >/dev/null 2>&1
}
trap ksu_finalize_hide EXIT
# 【音量条位置】底包按 Pad mini 写了「音量键在顶部」但没写哪一侧，音量条默认出现在左边。
# Y700 四代的音量键在右侧，这里告诉 SystemUI 在右边显示（要在 SystemUI 启动前设置）；若设为 0 则清除持久化属性恢复原厂左侧
if [ "$VOLUME_RIGHT" = 1 ]; then
  resetprop persist.oplus.software.audio.right_volume_key true
  SYSUI_SRC=/system_ext/priv-app/SystemUI/SystemUI.apk
  SYSUI_PATCH=$MODDIR/SystemUI_vol.apk
  SYSUI_SIG=$MODDIR/.sysui_src.sig
  if [ -f "$SYSUI_SRC" ]; then
    CUR_SIG=$(stat -c '%s:%Y' "$SYSUI_SRC" 2>/dev/null)
    OLD_SIG=$(cat "$SYSUI_SIG" 2>/dev/null)
    if [ ! -f "$SYSUI_PATCH" ] || [ -z "$CUR_SIG" ] || [ "$CUR_SIG" != "$OLD_SIG" ]; then
      if [ -f "$MODDIR/fab.dex" ] && CLASSPATH="$MODDIR/fab.dex" app_process /system/bin PatchSysUI "$SYSUI_SRC" "$SYSUI_PATCH" >/dev/null 2>&1; then
        echo "$CUR_SIG" > "$SYSUI_SIG"
      else
        rm -f "$SYSUI_PATCH" "$SYSUI_PATCH.tmp" "$SYSUI_SIG"
      fi
    fi
    if [ -f "$SYSUI_PATCH" ] && [ "$(cat "$SYSUI_SIG" 2>/dev/null)" = "$CUR_SIG" ]; then
      CTX_UI=$(ls -Z "$SYSUI_SRC" | awk '{print $1}')
      chmod 644 "$SYSUI_PATCH"; chown root:root "$SYSUI_PATCH"; [ -n "$CTX_UI" ] && chcon "$CTX_UI" "$SYSUI_PATCH"
      mount --bind "$SYSUI_PATCH" "$SYSUI_SRC"
    fi
  fi
  # 【游戏助手分应用音量条同步对齐】OplusGames 的 MultiVolumeView 在平板上硬编码了 verticalBias=0.25 与 paddingHorizontal=120/162dp，
  # 导致游戏内按音量键时分应用条掉在下方且离贴边主条过远；动态修补其 DEX 同步为 0.0913 与 (120/162 - (34-VOLUME_MARGIN_DP))dp
  GAMES_SRC=/my_stock/priv-app/OplusGames/OplusGames.apk
  GAMES_PATCH=$MODDIR/OplusGames_vol.apk
  GAMES_SIG=$MODDIR/.games_src.sig
  if [ -f "$GAMES_SRC" ]; then
    GM_DP=${VOLUME_MARGIN_DP:-4}
    CUR_GSIG="$(stat -c '%s:%Y' "$GAMES_SRC" 2>/dev/null):$GM_DP"
    OLD_GSIG=$(cat "$GAMES_SIG" 2>/dev/null)
    if [ ! -f "$GAMES_PATCH" ] || [ -z "$CUR_GSIG" ] || [ "$CUR_GSIG" != "$OLD_GSIG" ]; then
      if [ -f "$MODDIR/fab.dex" ] && CLASSPATH="$MODDIR/fab.dex" app_process /system/bin PatchSysUI --games "$GAMES_SRC" "$GAMES_PATCH" "$GM_DP" >/dev/null 2>&1; then
        echo "$CUR_GSIG" > "$GAMES_SIG"
      else
        rm -f "$GAMES_PATCH" "$GAMES_PATCH.tmp" "$GAMES_SIG"
      fi
    fi
    if [ -f "$GAMES_PATCH" ] && [ "$(cat "$GAMES_SIG" 2>/dev/null)" = "$CUR_GSIG" ]; then
      CTX_GM=$(ls -Z "$GAMES_SRC" | awk '{print $1}')
      chmod 644 "$GAMES_PATCH"; chown root:root "$GAMES_PATCH"; [ -n "$CTX_GM" ] && chcon "$CTX_GM" "$GAMES_PATCH"
      mount --bind "$GAMES_PATCH" "$GAMES_SRC"
    fi
  fi
else
  resetprop --delete persist.oplus.software.audio.right_volume_key 2>/dev/null
fi
# 【屏幕密度】直接改出厂密度（和 C16 包的做法一样），系统和「设置」都把它当默认值，不会再被清回 440。
# 必须在 system_server 启动前改，所以放在 post-fs-data。
[ "${DENSITY:-0}" -gt 0 ] 2>/dev/null && resetprop ro.sf.lcd_density "$DENSITY"

# 【应用系统化】把本机已动态缓存到 $MODDIR/sys_app_cache/ 的应用挂载进 /system/app（递归打 system_file SELinux 标签）
CACHE_DIR="$MODDIR/sys_app_cache"
if [ -n "$SYS_APPS" ] && [ -d "$CACHE_DIR" ] && [ -n "$(ls "$CACHE_DIR" 2>/dev/null)" ] && [ -d /system/app ]; then
  if ! grep -q " /system/app " /proc/mounts; then
    S=/dev/y700_sysapp_stage
    CTX_SYS=u:object_r:system_file:s0
    ok=1; ORIG=0; NEW=0
    mkdir -p "$S" && mount -t tmpfs -o mode=755 y700_sysapp_stage "$S" && chcon "$CTX_SYS" "$S" || ok=0
    if [ "$ok" = 1 ]; then
      for e in /system/app/*; do
        [ -e "$e" ] || continue
        n=${e##*/}; ORIG=$((ORIG + 1))
        mkdir "$S/$n" && chcon "$(ls -Zd "$e" | awk '{print $1}')" "$S/$n" && mount --bind "$e" "$S/$n" || { ok=0; break; }
      done
    fi
    if [ "$ok" = 1 ]; then
      for pkg in $SYS_APPS; do
        d="$CACHE_DIR/$pkg"
        [ -d "$d" ] && [ -f "$d/base.apk" ] || continue
        [ -e "$S/$pkg" ] && continue
        NEW=$((NEW + 1))
        chcon -R "$CTX_SYS" "$d" 2>/dev/null
        mkdir "$S/$pkg" && chcon "$CTX_SYS" "$S/$pkg" && mount --bind "$d" "$S/$pkg" || { ok=0; break; }
      done
    fi
    CNT=$(ls "$S" 2>/dev/null | wc -l)
    if [ "$ok" = 1 ] && [ "$CNT" -eq $((ORIG + NEW)) ] && [ "$NEW" -gt 0 ]; then
      if mount --rbind "$S" /system/app; then
        mount -o remount,bind,ro /system/app 2>/dev/null
        ksu_hide_mnt "$S"
        ksu_hide_mnt /system/app
        echo "$(date '+%m-%d %H:%M:%S') 已系统化挂载 $NEW 个应用（原有 $ORIG 个）" > "$MODDIR/sysapp.log"
      else
        umount -l "$S" 2>/dev/null
      fi
    else
      umount -l "$S" 2>/dev/null
    fi
  fi
fi
# 刷新率功能关闭：什么都不覆盖，守护也不启动
if [ "$VRR" != 1 ]; then touch "$MODDIR/.no_override"; exit 0; fi
SRC=/my_product/etc/oplus_vrr_config.json
OUT=$MODDIR/oplus_vrr_config.json
LOG=$MODDIR/vrr.log
read -r UP _ < /proc/uptime
echo "$(date '+%m-%d %H:%M:%S') post-fs-data start（开机后 ${UP%.*} 秒）" > "$LOG"

[ -f "$SRC" ] || { echo "原厂配置不存在：$SRC，跳过（守护不会启动）" >> "$LOG"; touch "$MODDIR/.no_override"; exit 0; }
if ! grep -q '"touch_idle": true' "$SRC" || ! grep -q '"refreshrate_director": true' "$SRC"; then
  echo "原厂配置格式变了（找不到 touch_idle / refreshrate_director），为安全起见不覆盖，守护不会启动" >> "$LOG"
  touch "$MODDIR/.no_override"; exit 0
fi
rm -f "$MODDIR/.no_override"

sed -e 's/"touch_idle": true/"touch_idle": false/' \
    -e 's/"hw_enable": true/"hw_enable": false/' \
    -e 's/"sw_enable": true/"sw_enable": false/' \
    -e 's/"refreshrate_director": true/"refreshrate_director": false/' \
    -e 's/"cvt": true/"cvt": false/' \
    -e 's/"frtc": true/"frtc": false/' \
    -e 's/"mvt_enable": true/"mvt_enable": false/' \
    -e 's/"mvt": true/"mvt": false/' \
    -e 's/"limit_fps_when_app_exit": true/"limit_fps_when_app_exit": false/' \
    -e 's/"feature_hybrid_acc" *: *true/"feature_hybrid_acc": false/' \
    -e 's/"feature_osync": [0-9]*/"feature_osync": 0/' "$SRC" > "$OUT"
grep -q '"touch_idle": false' "$OUT" && grep -q '"refreshrate_director": false' "$OUT" \
  || { echo "生成失败，不覆盖" >> "$LOG"; rm -f "$OUT"; touch "$MODDIR/.no_override"; exit 0; }

CTX=$(ls -Z "$SRC" | awk '{print $1}')
chmod 644 "$OUT"; chown root:root "$OUT"; chcon "$CTX" "$OUT"
if mount --bind "$OUT" "$SRC"; then
  ksu_hide_mnt "$SRC"
  echo "已覆盖 vrr 配置：touch_idle/hw/sw/director/cvt/frtc/mvt/exit_limit/hybrid_acc 全关，osync=0" >> "$LOG"
else
  echo "bind mount 失败，守护不会启动" >> "$LOG"; touch "$MODDIR/.no_override"; exit 0
fi

RSRC=/my_product/etc/refresh_rate_config.xml
ROUT=$MODDIR/refresh_rate_config.xml
if [ -f "$RSRC" ] && grep -q '</refresh_rate_config>' "$RSRC"; then
  N=$(grep -c '<item ' "$RSRC")
  grep -v '^[[:space:]]*<item ' "$RSRC" | sed \
    -e 's/defaultRateId="[^"]*"/defaultRateId="7-7-7-7-7"/' \
    -e 's/enableAppSwitchBoost="true"/enableAppSwitchBoost="false"/' \
    -e 's/voiceSceneLowRate="true"/voiceSceneLowRate="false"/' > "$ROUT"
  chmod 644 "$ROUT"; chown root:root "$ROUT"; chcon "$(ls -Z "$RSRC" | awk '{print $1}')" "$ROUT"
  mount --bind "$ROUT" "$RSRC" && { ksu_hide_mnt "$RSRC"; echo "已清空应用刷新率名单（原 $N 条）并锁定默认高刷" >> "$LOG"; }
fi

resetprop ro.oplus.media.ovfr false
# SurfaceFlinger 自带的「触摸计时器 + 按内容选刷新率」：抬手后它会按画面内容自己降到 60，和守护抢，关掉
resetprop ro.surface_flinger.set_touch_timer_ms 0
resetprop ro.surface_flinger.use_content_detection_for_refresh_rate false
resetprop vendor.display.enable_dpps_dynamic_fps 0
resetprop vendor.display.enable_optimal_refresh_rate 0
resetprop vendor.display.enable_idle_content_fps_hint 0
echo "已设置属性：touch_timer=$(getprop ro.surface_flinger.set_touch_timer_ms) content_detection=$(getprop ro.surface_flinger.use_content_detection_for_refresh_rate) ro.oplus.media.ovfr=$(getprop ro.oplus.media.ovfr) dpps/optimal/idle_hint=$(getprop vendor.display.enable_dpps_dynamic_fps)$(getprop vendor.display.enable_optimal_refresh_rate)$(getprop vendor.display.enable_idle_content_fps_hint)" >> "$LOG"
