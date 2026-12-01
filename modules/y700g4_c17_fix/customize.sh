SKIPUNZIP=0
ui_print "- 拯救者 Y700 四代 · C17 终极修复补丁 v3.1"
ui_print "  ① 零-fork 刷新率 v5.0  ② 桌面适配  ③ 音量条+游戏分应用音量同步对齐  ④ 禁V8强制换字体  ⑤ 反诈/遥测拦截  ⑥ 应用系统化/Scene保活  ⑦ 断网/网络/小核/隐藏挂载"
ui_print "- 零外部依赖（无需 meta-overlayfs / LSPosed），开关：config.conf（改完重启生效）"

# 自动识别 Root 管理器与挂载隐藏能力（兼容 Magisk / APatch / KernelSU 及各分支）
if [ -n "$KSU" ] || [ -x /data/adb/ksud ]; then
  KSU_BIN=/data/adb/ksud
  KSU_V=$("$KSU_BIN" -V 2>/dev/null || echo "${KSU_VER:-KernelSU}")
  ui_print "- Root 管理器：KernelSU（$KSU_V）"
  META_FOUND=""
  for mp in /data/adb/modules/*/module.prop; do
    [ -f "$mp" ] || continue
    mdir=${mp%/module.prop}
    [ -f "$mdir/disable" ] && continue
    if grep -qE '^metamodule[[:space:]]*=[[:space:]]*(1|true)' "$mp" 2>/dev/null; then
      mname=$(grep -m1 '^name=' "$mp" | cut -d= -f2-)
      META_FOUND="${META_FOUND:+$META_FOUND, }${mname:-${mdir##*/}}"
    fi
  done
  if [ -n "$META_FOUND" ]; then
    ui_print "  ✓ 已检测到元模块：$META_FOUND（开机时会自动一并隐藏其残留挂载点）"
  else
    ui_print "  ✓ 未检测到元模块：本模块采用 skip_mount 独立挂载，无需 meta-overlayfs 也能完整运行并隐藏自身挂载"
    ui_print "    （仅当你安装其他修改系统分区的普通模块时，原版 KSU 才需要额外安装元模块）"
  fi
  if [ -x "$KSU_BIN" ] && "$KSU_BIN" kernel umount --help >/dev/null 2>&1; then
    KU_STATE=$("$KSU_BIN" feature get kernel_umount 2>/dev/null | grep -oE '[01]' | head -n 1)
    if [ "$KU_STATE" = "0" ]; then
      "$KSU_BIN" feature set kernel_umount 1 >/dev/null 2>&1 && ui_print "  ✓ 已自动开启 KernelSU 内核级挂载隐藏（kernel_umount）"
    else
      ui_print "  ✓ KernelSU 内核级挂载隐藏（kernel_umount）已就绪，将自动隐藏全部 6 项挂载（含音量条）"
    fi
  else
    ui_print "  ! 提示：当前 KernelSU 版本不支持 ksud kernel umount 命令，建议升级 KSU 或配合支持卸载隐藏的元模块"
  fi
elif [ -n "$APATCH" ] || [ -x /data/adb/apd ]; then
  ui_print "- Root 管理器：APatch（自带内核级排除隐藏，无需额外元模块）"
elif [ -n "$MAGISK_VER" ] || [ -d /data/adb/magisk ]; then
  ui_print "- Root 管理器：Magisk ${MAGISK_VER:-}（自带 Magic Mount 与排除列表隐藏，无需额外元模块）"
else
  ui_print "- Root 管理器：未识别（将按通用模式运行，挂载隐藏按实际环境自动适配）"
fi

SDK=$(getprop ro.build.version.sdk)
[ "${SDK:-0}" -ge 37 ] 2>/dev/null || ui_print "! 提醒：当前不是安卓 17（SDK=$SDK），本模块按 ColorOS 17 写的，可能不完全适用"
[ -f /my_product/etc/oplus_vrr_config.json ] || ui_print "! 提醒：没找到 oplus_vrr_config.json，刷新率功能不会生效（其他五项功能不受影响）"

# 升级时保留用户改过的配置和游戏名单
OLD=/data/adb/modules/y700g4_c17_fix

# 第一次安装：问要不要把桌面设成 8×6（升级时不再问）
ui_print " "
ui_print "- 界面适配说明：桌面布局只针对 8×6 和 7×5 两种调过，其他布局不保证效果"
if [ ! -d "$OLD" ]; then
  ui_print "- 要把桌面设成 8×6 吗？（推荐，优化得最好）"
  ui_print "    音量加 = 设成 8×6      音量减 = 保持现在的布局"
  ui_print "    10 秒内不按，默认设成 8×6"
  key=""; end=$(( $(date +%s) + 10 ))
  while [ -z "$key" ] && [ "$(date +%s)" -lt "$end" ]; do
    ev=$(timeout 1 getevent -qlc 1 2>/dev/null)
    case "$ev" in
      *KEY_VOLUMEUP*DOWN*) key=up ;;
      *KEY_VOLUMEDOWN*DOWN*) key=down ;;
    esac
  done
  if [ "$key" = down ]; then
    ui_print "- 好的，保持现在的布局（以后可在桌面设置里自己切换）"
  else
    touch "$MODPATH/.set_grid_8x6"
    ui_print "- 好的，重启后桌面会设成 8×6（只设这一次，以后可自由切换）"
  fi
  ui_print " "
fi
[ -f "$OLD/.set_grid_8x6" ] && touch "$MODPATH/.set_grid_8x6"
if [ -f "$OLD/games.txt" ]; then cp -f "$OLD/games.txt" "$MODPATH/games.txt"; ui_print "- 已保留原来的 games.txt"; fi
# 配置：沿用旧文件里已有的值，新版本新增的配置项从新文件补进去
if [ -f "$OLD/config.conf" ]; then
  NEW="$MODPATH/config.conf"; cp -f "$OLD/config.conf" "$MODPATH/config.old"
  add=""; cmt=""
  while IFS= read -r l; do
    case "$l" in
      \#\ =====*) cmt="" ;;
      \#*) cmt="${cmt}${l}
" ;;
      [A-Z]*=*)
        k=${l%%=*}
        grep -qE "^[[:space:]]*$k=" "$MODPATH/config.old" || add="${add}${cmt}${l}
"
        cmt="" ;;
      *) cmt="" ;;
    esac
  done < "$NEW"
  cp -f "$MODPATH/config.old" "$NEW"; rm -f "$MODPATH/config.old"
  [ -n "$add" ] && printf '
# ===== 新版本新增的配置 =====
%s' "$add" >> "$NEW"
  ui_print "- 已保留原来的 config.conf（新增配置项连同说明已补到末尾）"
fi

# 旧的单独模块和本模块功能重复（两个刷新率守护会互相抢），装完重启时自动移除
for m in vrr_tune y700_launcher_fix y700_ipv6_fix net_tune_vps mod_littlecore; do
  if [ -d "/data/adb/modules/$m" ]; then
    touch "/data/adb/modules/$m/remove"
    ui_print "- 检测到旧模块 $m，已标记重启后移除（功能已合并进本模块）"
  fi
done

set_perm_recursive "$MODPATH" 0 0 0755 0644
chmod 755 "$MODPATH/post-fs-data.sh" "$MODPATH/service.sh" "$MODPATH/refresh_daemon.sh" "$MODPATH/uninstall.sh" 2>/dev/null

# 同步本机已安装的 SYS_APPS 到系统化缓存（不打包任何第三方 APK，装完重启直接生效 SYSTEM 身份）
SYS_APPS="com.omarea.vtools"
[ -f "$MODPATH/config.conf" ] && . "$MODPATH/config.conf"
if [ -n "$SYS_APPS" ]; then
  mkdir -p "$MODPATH/sys_app_cache"
  for pkg in $SYS_APPS; do
    apath=$(pm path "$pkg" 2>/dev/null | head -n 1 | sed 's/^package://')
    if [ -n "$apath" ] && [ -f "$apath" ]; then
      adir=${apath%/*}
      dst="$MODPATH/sys_app_cache/$pkg"
      mkdir -p "$dst"
      cp -f "$adir"/*.apk "$dst/" 2>/dev/null
      chmod 755 "$dst"; chmod 644 "$dst"/*.apk 2>/dev/null
      chown -R root:root "$dst" 2>/dev/null
      chcon -R u:object_r:system_file:s0 "$dst" 2>/dev/null
      ui_print "- 已从本机同步系统化缓存：$pkg（重启即生效系统应用）"
    fi
  done
fi

# 本地动态修补音量面板布局与平行展开动画（不打包 APK，仅根据当前 ROM 的 SystemUI.apk 现场生成缓存副本）
SYSUI_SRC=/system_ext/priv-app/SystemUI/SystemUI.apk
if [ -f "$SYSUI_SRC" ] && [ -f "$MODPATH/fab.dex" ]; then
  if grep -q 'SystemUI.apk' /proc/mounts 2>/dev/null && [ -f "$OLD/SystemUI_vol.apk" ] && [ -f "$OLD/.sysui_src.sig" ]; then
    cp -f "$OLD/SystemUI_vol.apk" "$MODPATH/SystemUI_vol.apk"
    cp -f "$OLD/.sysui_src.sig" "$MODPATH/.sysui_src.sig"
    ui_print "- 已复用当前 ROM 对应的音量面板缓存副本"
  elif ! grep -q 'SystemUI.apk' /proc/mounts 2>/dev/null; then
    if CLASSPATH="$MODPATH/fab.dex" app_process /system/bin PatchSysUI "$SYSUI_SRC" "$MODPATH/SystemUI_vol.apk" >/dev/null 2>&1; then
      stat -c '%s:%Y' "$SYSUI_SRC" > "$MODPATH/.sysui_src.sig"
      ui_print "- 已在本机动态生成音量面板适配副本（重启即生效，卸载完全还原）"
    else
      rm -f "$MODPATH/SystemUI_vol.apk" "$MODPATH/SystemUI_vol.apk.tmp" "$MODPATH/.sysui_src.sig"
      ui_print "! 提醒：当前 SystemUI 结构不匹配，已跳过音量面板修补（不影响其他功能）"
    fi
  fi
fi
