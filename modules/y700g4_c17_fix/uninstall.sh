#!/system/bin/sh
MODDIR=${0%/*}
export PATH="/data/adb/ksu/bin:/data/adb/ap/bin:/data/adb/magisk:$PATH"
# 刷新率与后台循环：停守护，交还系统
[ -f "$MODDIR/daemon.pid" ] && kill -TERM -"$(cat "$MODDIR/daemon.pid")" 2>/dev/null
if [ -f "$MODDIR/bg.pids" ]; then
  for bp in $(cat "$MODDIR/bg.pids" 2>/dev/null); do
    [ -n "$bp" ] || continue
    for cp in $(ps -A -o PID=,PPID= | awk -v p="$bp" '$2==p {print $1}'); do kill -TERM "$cp" 2>/dev/null; done
    kill -TERM "$bp" 2>/dev/null
  done
  rm -f "$MODDIR/bg.pids"
fi
service call SurfaceFlinger 1035 i32 -1 >/dev/null 2>&1
# 桌面与音量条适配：关掉覆盖
for o in y700_port y700_land y700_lau y700_vol y700_volport y700_ind_land y700_ind_port y700_gridup y700_lau_land; do
  cmd overlay disable com.android.shell:$o >/dev/null 2>&1
done
# IPv6：恢复
for f in /proc/sys/net/ipv6/conf/wlan*/disable_ipv6; do echo 0 > "$f"; done
# 音量条、Scene 锁：恢复
resetprop --delete persist.oplus.software.audio.right_volume_key 2>/dev/null
umount -l /system_ext/priv-app/SystemUI/SystemUI.apk 2>/dev/null
umount -l /my_stock/priv-app/OplusGames/OplusGames.apk 2>/dev/null
/system/bin/chattr -i /data/data/com.omarea.vtools/files/features/refresh_rate.conf 2>/dev/null
# 反诈与遥测组件、防火墙规则：全部恢复原厂状态
for p in com.coloros.securityguard com.oplus.appdetail com.coloros.remoteguardservice com.coloros.securepay \
  com.oplus.framework.network.drs com.oplus.statistics.rom com.oplus.globalcollect com.heytap.openid \
  com.oplus.onetrace com.oplus.olc com.oplus.qualityprotect com.oplus.ota com.oplus.cota \
  com.oplus.sau com.oplus.sauhelper com.oplus.upgradeguide; do
  pm enable "$p" >/dev/null 2>&1
done
for c in com.oplus.safecenter/.accessibility.provider.FraudRiskProvider \
  com.coloros.phonemanager/com.oplus.phonemanager.virusdetect.receiver.RealTimeMonitorReceiver \
  com.coloros.phonemanager/com.oplus.phonemanager.virusdetect.riskapptips.AppSwitchNotifyReceiver \
  com.coloros.phonemanager/com.oplus.phonemanager.virusdetect.service.RemoteAppScanService \
  com.coloros.phonemanager/com.oplus.phonemanager.virusdetect.service.RemoteVirusService \
  com.coloros.phonemanager/com.oplus.phonemanager.virusdetect.service.AutoTestScanApksService \
  com.coloros.phonemanager/com.oplus.phonemanager.virusdetect.provider.AppRiskPackageProvider \
  com.coloros.phonemanager/com.oplus.phonemanager.virusdetect.provider.AppRiskProvider \
  com.coloros.phonemanager/com.oplus.phonemanager.virusdetect.provider.RiskDataInternalProvider \
  com.coloros.phonemanager/com.oplus.phonemanager.virusdetect.provider.RiskDetectDataProvider \
  com.coloros.phonemanager/com.oplus.phonemanager.common.provider.FraudDetectRuleFilePipeProvider \
  com.coloros.phonemanager/com.oplus.phonemanager.common.provider.VirusContentProvider \
  com.coloros.phonemanager/com.oplus.phonemanager.aivoicecalldetect.service.AiVoiceDetectForegroundService \
  com.coloros.phonemanager/com.oplus.phonemanager.aivoicecalldetect.trigger.SimCallDetectTriggerService \
  com.coloros.phonemanager/com.oplus.phonemanager.aivoicecalldetect.trigger.VoipCallDetectTriggerReceiver \
  com.coloros.phonemanager/com.oplus.phonemanager.aivoicecalldetect.receiver.InCallRiskDialogReceiver \
  com.coloros.phonemanager/com.oplus.phonemanager.aivoicecalldetect.provider.AiVoiceDetectProvider \
  com.coloros.phonemanager/com.oplus.phonemanager.aivoicecalldetect.provider.FeedbackFileLogProvider \
  com.coloros.phonemanager/com.oplus.phonemanager.deepfakedetect.service.DeepfakeForegroundService \
  com.coloros.phonemanager/com.oplus.drs.rom.sdk.comm.provider.StandaloneTrackProvider \
  com.coloros.phonemanager/com.oplus.nearx.track.internal.storage.data.EventContentProvider \
  com.coloros.phonemanager/com.oplus.nearx.track.internal.storage.db.app.track.dao.TrackEventProvider \
  com.coloros.phonemanager/com.oplus.nearx.track.internal.storage.db.app.balance.dao.BalanceEventProvider \
  com.coloros.phonemanager/com.oplus.nearx.track.internal.storage.db.common.dao.TrackCommonProvider; do
  pm enable "$c" >/dev/null 2>&1
done
for fp in com.coloros.phonemanager com.coloros.securityguard com.oplus.appdetail; do
  uid=$(pm list packages -U "$fp" 2>/dev/null | sed -n "s/^package:$fp uid:\([0-9][0-9]*\).*/\1/p" | head -n 1)
  [ -n "$uid" ] && [ "$uid" -ge 10000 ] 2>/dev/null || continue
  for ipt in /system/bin/iptables /system/bin/ip6tables; do
    [ -x "$ipt" ] || continue
    while $ipt -D OUTPUT -m owner --uid-owner "$uid" -j REJECT 2>/dev/null; do :; done
  done
done
# 清理应用系统化挂载缓存（重启即恢复原厂 /system/app）
rm -rf "$MODDIR/sys_app_cache" 2>/dev/null
