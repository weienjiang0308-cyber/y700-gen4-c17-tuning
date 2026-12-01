import java.io.*;
import java.lang.reflect.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

// Y700 四代 ColorOS 17 智能刷新率单进程原生守护（v5.0）
// 零外部 getevent/grep/service 子进程 fork，进程内直读 /dev/input/event* 并直调 SurfaceFlinger Binder
// 用法：CLASSPATH=fab.dex app_process /system/bin VrrDaemon <MODDIR>
public class VrrDaemon {
    private static final String SF_TOKEN = "android.ui.ISurfaceComposer";
    private static final int SF_TX_SHOW_REFRESH = 1034;
    private static final int SF_TX_SET_MODE = 1035;

    // 配置参数（从 config.conf 读取）
    private final File modDir;
    private final File logFile;
    private final File disableFile;
    private final File pidFile;
    private int touchHz = 165, idleHz = 30, videoHz = 120, gameHz = 165, contentHz = 120;
    private int rotateHz = 165, rotateSec = 5, rotateDetect = 1, idleSec = 5, checkSec = 2, offSec = 10;
    private int gameGpu = 30, contentGpu = 3, idleReassert = 1, niceVal = 10, debug = 0, volkey = 1, showRefresh = 0;
    private String cpuset = "background";

    // 模式索引
    private int iTouch = -1, iIdle = -1, iVideo = -1, iGame = -1, iContent = -1, iRotate = -1;

    // 硬件路径
    private final List<File> touchDevs = new ArrayList<>();
    private final List<File> keyDevs = new ArrayList<>();
    private final List<File> pwrDevs = new ArrayList<>();
    private File blFile;
    private File gpuFile;
    private File vidcFile;
    private String vidcIrq;
    private File topAppFile;
    private final Set<String> games = new HashSet<>();
    private int sdkVersion = 37;

    // Binder 反射缓存
    private Method mGetService;
    private Method mParcelObtain;
    private Method mParcelRecycle;
    private Method mWriteToken;
    private Method mWriteInt;
    private Method mTransact;
    private Object sfBinder;
    private final Object sfLock = new Object();

    // 状态机共享变量（受 stateLock 保护）
    private final Object stateLock = new Object();
    private volatile boolean running = true;
    private boolean touching = false;
    private String curState = "";
    private long untilMs = 0;
    private long wakeAtMs = 0;
    private int reassertLeft = 0;
    private int idleReassertCnt = 0;
    private long vprev = 0;
    private int highGpuCnt = 0;
    private String lastTopAppList = "-";
    private boolean lastFgGame = false;
    private String lastFgPkg = "";
    private boolean eventPending = false;

    private final ScheduledExecutorService sched = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "vrr-reassert");
        t.setDaemon(true);
        return t;
    });
    private volatile Process logcatProc;
    private final byte[] smallBuf = new byte[512];

    public VrrDaemon(File modDir) {
        this.modDir = modDir;
        this.logFile = new File(modDir, "vrr.log");
        this.disableFile = new File(modDir, "disable");
        this.pidFile = new File(modDir, "daemon.pid");
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("用法: VrrDaemon <MODDIR>");
            System.exit(2);
        }
        new VrrDaemon(new File(args[0])).run();
    }

    private void run() throws Exception {
        loadConfig();
        loadGames();
        initBinder();

        // 等待系统启动完成
        while (!"1".equals(getProp("sys.boot_completed"))) {
            Thread.sleep(2000);
        }
        Thread.sleep(2000);
        sdkVersion = parseInt(getProp("ro.build.version.sdk"), 37);

        if (!detectDisplayModes()) {
            log("错误：无法识别屏幕刷新率模式");
            System.exit(1);
        }
        detectHardware();
        if (touchDevs.isEmpty()) {
            log("错误：没找到触摸屏输入设备");
            System.exit(1);
        }

        applyProcessScheduling();
        writeText(pidFile, String.valueOf(getMyPid()) + "\n");

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            running = false;
            Process p = logcatProc;
            if (p != null) p.destroy();
            sched.shutdownNow();
            releaseSf();
            pidFile.delete();
        }, "vrr-shutdown"));

        if (showRefresh == 1) {
            setShowRefresh(true);
        }
        if (sdkVersion >= 37) {
            runQuiet("cmd", "protolog_configuration", "logcat", "disable", "WM_DEBUG_ORIENTATION");
        }

        log("启动 v5.0(单进程零fork, cpuset=" + cpuset + " nice=" + niceVal + ")：触摸=" + touchHz
                + " 静止" + idleSec + "s=" + idleHz + " 视频=" + videoHz
                + " 画面在动(GPU≥" + contentGpu + "%)=" + contentHz
                + " 游戏(名单" + games.size() + "个/GPU≥" + gameGpu + "%)=" + gameHz
                + " 旋转=" + (rotateDetect == 1 ? (rotateHz + "×" + rotateSec + "s") : "关")
                + " 触摸=" + devNames(touchDevs) + " 音量键=" + devNames(keyDevs) + " 电源键=" + devNames(pwrDevs));

        // 启动输入事件监听线程（每个物理设备一个纯内核阻塞线程，无触控 0 CPU）
        for (File dev : touchDevs) startInputThread(dev, 0);
        for (File dev : keyDevs) startInputThread(dev, 1);
        for (File dev : pwrDevs) startInputThread(dev, 2);

        // 启动单个 logcat 监听线程（转屏 + 亮灭屏）
        startLogcatThread();

        // 初始状态：切触摸高刷，保持 idleSec
        synchronized (stateLock) {
            setModeLocked("touch", iTouch, 0, 0);
            holdLocked(idleSec);
            vprev = readVidc();
            highGpuCnt = 0;
        }

        // 主状态机循环
        mainLoop();
    }

    private void mainLoop() {
        while (running) {
            if (disableFile.exists()) {
                releaseSf();
                log("模块已禁用，退出");
                System.exit(0);
            }

            long waitMs;
            synchronized (stateLock) {
                if (eventPending) {
                    eventPending = false;
                    continue;
                }
                if (touching) {
                    waitMs = 0; // 按着屏幕期间无限期等待抬起事件
                } else {
                    long now = System.currentTimeMillis();
                    if (untilMs > 0) {
                        long rem = untilMs - now;
                        waitMs = rem > 0 ? Math.min(1000L, rem) : 0;
                    } else if ("off".equals(curState)) {
                        waitMs = offSec * 1000L;
                    } else {
                        waitMs = checkSec * 1000L;
                    }
                }
                if (waitMs > 0 || touching) {
                    try {
                        if (touching) stateLock.wait();
                        else stateLock.wait(waitMs);
                    } catch (InterruptedException ignored) {
                        if (!running) break;
                    }
                }
                if (eventPending) {
                    eventPending = false;
                    continue;
                }
                if (touching) continue;

                long now = System.currentTimeMillis();
                if (untilMs > 0) {
                    if (now < untilMs) {
                        if (!isScreenOn()) {
                            if ("wake".equals(curState) && (now - wakeAtMs) < 2000L) {
                                continue;
                            }
                            untilMs = 0;
                            releaseSf();
                            curState = "off";
                            if (debug == 1) log("-> 熄屏，交还系统");
                            continue;
                        }
                        // 保持期内每秒零-fork 直调 Binder 补发一次
                        if ("touch".equals(curState) || "wake".equals(curState)) {
                            setSfMode(iTouch);
                        } else if ("rotate".equals(curState)) {
                            setSfMode(iRotate);
                        }
                        continue;
                    }
                    untilMs = 0;
                }

                if (!isScreenOn()) {
                    if (!"off".equals(curState)) {
                        releaseSf();
                        curState = "off";
                        if (debug == 1) log("-> 熄屏，交还系统");
                    }
                    continue;
                }

                long vc = readVidc();
                long dv = vc - vprev;
                vprev = vc;
                int gb = readGpuBusy();
                int base;
                if ("idle".equals(curState)) base = idleHz * 8 / 100;
                else if ("video".equals(curState)) base = videoHz * 8 / 100;
                else if ("content".equals(curState)) base = contentHz * 8 / 100;
                else base = touchHz * 8 / 100;

                if (gb >= gameGpu) highGpuCnt++;
                else highGpuCnt = 0;

                if (isForegroundGame()) {
                    setModeLocked("game", iGame, gb, dv, base);
                } else if (dv >= 10) {
                    setModeLocked("video", iVideo, gb, dv, base);
                } else if (highGpuCnt >= 2) {
                    setModeLocked("game", iGame, gb, dv, base);
                } else if (gb >= contentGpu + base) {
                    // 防单帧毛刺（160MHz 低频下切档重绘/通知闪一帧会脉冲到 20%+）：非 content 状态时隔 250ms 复采一次确认
                    if (!"content".equals(curState)) {
                        try { stateLock.wait(250); } catch (InterruptedException ignored) {}
                        if (eventPending || touching || !running) continue;
                        int gb2 = readGpuBusy();
                        if (gb2 >= contentGpu + base) {
                            setModeLocked("content", iContent, gb2, dv, base);
                        } else {
                            setModeLocked("idle", iIdle, gb2, dv, base);
                        }
                    } else {
                        setModeLocked("content", iContent, gb, dv, base);
                    }
                } else {
                    setModeLocked("idle", iIdle, gb, dv, base);
                }
            }
        }
    }

    private void setModeLocked(String state, int modeIdx, int gb, long dv) {
        setModeLocked(state, modeIdx, gb, dv, 0);
    }

    private void setModeLocked(String state, int modeIdx, int gb, long dv, int base) {
        if (state.equals(curState)) {
            // 与 v4.5 一致的底噪过滤补发逻辑
            boolean active;
            if ("idle".equals(curState) && reassertLeft == 0) {
                active = (gb > base + 1) || (dv > 0);
            } else {
                active = (gb > base) || (dv > 0);
            }
            if (!active) return;
            if (reassertLeft > 0) {
                reassertLeft--;
                setSfMode(modeIdx);
            } else if ("idle".equals(curState)) {
                idleReassertCnt++;
                if (idleReassertCnt % Math.max(1, idleReassert) == 0) setSfMode(modeIdx);
            } else {
                setSfMode(modeIdx);
            }
            return;
        }
        setSfMode(modeIdx);
        curState = state;
        reassertLeft = 3;
        if (debug == 1) {
            log("-> " + state + (lastFgPkg.isEmpty() ? "" : " (" + lastFgPkg + ")") + " gpu=" + gb + " vidc=" + dv);
        }
    }

    private void holdLocked(int sec) {
        untilMs = System.currentTimeMillis() + sec * 1000L;
    }

    private void onTouchOrVolDown() {
        synchronized (stateLock) {
            touching = true;
            curState = "";
            setModeLocked("touch", iTouch, 0, 0);
            eventPending = true;
            stateLock.notifyAll();
        }
    }

    private void onTouchOrVolUp() {
        synchronized (stateLock) {
            touching = false;
            vprev = readVidc();
            highGpuCnt = 0;
            long now = System.currentTimeMillis();
            if (!(("rotate".equals(curState) || "wake".equals(curState)) && untilMs > now + idleSec * 1000L)) {
                holdLocked(idleSec);
            }
            eventPending = true;
            stateLock.notifyAll();
        }
    }

    private void onPowerDown() {
        synchronized (stateLock) {
            if (!isScreenOn() || "off".equals(curState)) {
                doWakeLocked();
            } else {
                touching = true;
                curState = "";
                setModeLocked("touch", iTouch, 0, 0);
            }
            eventPending = true;
            stateLock.notifyAll();
        }
    }

    private void onPowerUp() {
        synchronized (stateLock) {
            touching = false;
            vprev = readVidc();
            highGpuCnt = 0;
            if (!"wake".equals(curState)) {
                holdLocked(idleSec);
            }
            eventPending = true;
            stateLock.notifyAll();
        }
    }

    private void doWakeLocked() {
        long now = System.currentTimeMillis();
        if ("wake".equals(curState) && (now - wakeAtMs) < 1000L) return;
        wakeAtMs = now;
        touching = false;
        vprev = readVidc();
        highGpuCnt = 0;
        curState = "";
        setModeLocked("wake", iTouch, 0, 0);
        holdLocked(idleSec);
        // 面板上电完成点（~228ms）前后三次零-fork 补发
        sched.schedule(() -> setSfMode(iTouch), 150, TimeUnit.MILLISECONDS);
        sched.schedule(() -> setSfMode(iTouch), 300, TimeUnit.MILLISECONDS);
        sched.schedule(() -> { if (isScreenOn()) setSfMode(iTouch); }, 600, TimeUnit.MILLISECONDS);
    }

    private void onWakeSignal() {
        synchronized (stateLock) {
            doWakeLocked();
            eventPending = true;
            stateLock.notifyAll();
        }
    }

    private void onSleepAnimSignal() {
        synchronized (stateLock) {
            touching = false;
            if (!"touch".equals(curState) && !"wake".equals(curState) && !"rotate".equals(curState)) {
                setSfMode(iTouch);
            }
            curState = "sleep_anim";
            holdLocked(1);
            eventPending = true;
            stateLock.notifyAll();
        }
    }

    private void onRotateSignal() {
        synchronized (stateLock) {
            if (touching) {
                setSfMode(iRotate);
            } else {
                curState = "";
                setModeLocked("rotate", iRotate, 0, 0);
                holdLocked(rotateSec);
            }
            sched.schedule(() -> setSfMode(iRotate), 300, TimeUnit.MILLISECONDS);
            sched.schedule(() -> setSfMode(iRotate), 900, TimeUnit.MILLISECONDS);
            eventPending = true;
            stateLock.notifyAll();
        }
    }

    // kind: 0=touch, 1=volkey, 2=pwrkey
    private void startInputThread(File dev, int kind) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[24 * 16];
            ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
            while (running) {
                try (FileInputStream fis = new FileInputStream(dev)) {
                    while (running) {
                        int n = fis.read(buf);
                        if (n < 24) break;
                        int cnt = n / 24;
                        for (int i = 0; i < cnt; i++) {
                            int off = i * 24;
                            int type = bb.getShort(off + 16) & 0xffff;
                            if (type != 1) continue; // EV_KEY
                            int code = bb.getShort(off + 18) & 0xffff;
                            int val = bb.getInt(off + 20);
                            if (val == 2) continue; // 忽略长按重复
                            if (kind == 0 && code == 0x014a) { // BTN_TOUCH
                                if (val == 1) onTouchOrVolDown();
                                else onTouchOrVolUp();
                            } else if (kind == 1 && (code == 0x0072 || code == 0x0073)) { // VOL_DOWN/UP
                                if (val == 1) onTouchOrVolDown();
                                else onTouchOrVolUp();
                            } else if (kind == 2 && code == 0x0074) { // KEY_POWER
                                if (val == 1) onPowerDown();
                                else onPowerUp();
                            }
                        }
                    }
                } catch (Throwable ignored) {
                    try { Thread.sleep(2000); } catch (InterruptedException e) { break; }
                }
            }
        }, "vrr-in-" + dev.getName());
        t.setDaemon(true);
        t.start();
    }

    private void startLogcatThread() {
        Thread t = new Thread(() -> {
            while (running) {
                String ssPid = findPidOf("system_server");
                if (ssPid == null) {
                    try { Thread.sleep(3000); } catch (InterruptedException e) { break; }
                    continue;
                }
                List<String> cmd = new ArrayList<>();
                cmd.add("/system/bin/nice"); cmd.add("-n"); cmd.add(String.valueOf(niceVal));
                cmd.add("/system/bin/logcat");
                cmd.add("-b"); cmd.add("system");
                cmd.add("-v"); cmd.add("raw");
                cmd.add("-T"); cmd.add((System.currentTimeMillis() / 1000L) + ".0");
                cmd.add("--pid=" + ssPid);
                if (rotateDetect == 1) {
                    if (sdkVersion >= 37) {
                        cmd.add("-e"); cmd.add("^(Display id 0 rotation changed to|Waking up from|Going to sleep)");
                        cmd.add("WindowManager:I"); cmd.add("PowerManagerService:I"); cmd.add("*:S");
                    } else {
                        runQuiet("cmd", "window", "logging", "enable-text", "WM_DEBUG_ORIENTATION");
                        cmd.add("-e"); cmd.add("^(onProposedRotationChanged|Waking up from|Going to sleep)");
                        cmd.add("WindowManager:V"); cmd.add("PowerManagerService:I"); cmd.add("*:S");
                    }
                } else {
                    cmd.add("-e"); cmd.add("^(Waking up from|Going to sleep)");
                    cmd.add("PowerManagerService:I"); cmd.add("*:S");
                }
                try {
                    Process p = new ProcessBuilder(cmd).redirectErrorStream(false).start();
                    logcatProc = p;
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while (running && (line = br.readLine()) != null) {
                            if (line.startsWith("Waking up")) onWakeSignal();
                            else if (line.startsWith("Going to sleep")) onSleepAnimSignal();
                            else if (line.startsWith("Display id 0 rotation changed to") || line.startsWith("onProposedRotationChanged")) onRotateSignal();
                        }
                    }
                    p.waitFor();
                } catch (Throwable ignored) {
                } finally {
                    logcatProc = null;
                }
                try { Thread.sleep(5000); } catch (InterruptedException e) { break; }
            }
        }, "vrr-logcat");
        t.setDaemon(true);
        t.start();
    }

    // ---- Binder 直连 SurfaceFlinger ----
    private void initBinder() throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        mGetService = sm.getMethod("getService", String.class);
        Class<?> parcel = Class.forName("android.os.Parcel");
        mParcelObtain = parcel.getMethod("obtain");
        mParcelRecycle = parcel.getMethod("recycle");
        mWriteToken = parcel.getMethod("writeInterfaceToken", String.class);
        mWriteInt = parcel.getMethod("writeInt", int.class);
        Class<?> ibinder = Class.forName("android.os.IBinder");
        mTransact = ibinder.getMethod("transact", int.class, parcel, parcel, int.class);
        sfBinder = mGetService.invoke(null, "SurfaceFlinger");
    }

    private void sfTransactInt(int code, int val) {
        synchronized (sfLock) {
            for (int attempt = 0; attempt < 2; attempt++) {
                Object data = null;
                Object reply = null;
                try {
                    if (sfBinder == null) sfBinder = mGetService.invoke(null, "SurfaceFlinger");
                    if (sfBinder == null) return;
                    data = mParcelObtain.invoke(null);
                    reply = mParcelObtain.invoke(null);
                    mWriteToken.invoke(data, SF_TOKEN);
                    mWriteInt.invoke(data, val);
                    mTransact.invoke(sfBinder, code, data, reply, 0);
                    return;
                } catch (Throwable t) {
                    sfBinder = null; // 可能是 SurfaceFlinger 重启导致 DeadObjectException，重试一次重连
                } finally {
                    if (data != null) {
                        try { mParcelRecycle.invoke(data); } catch (Throwable ignored) {}
                    }
                    if (reply != null) {
                        try { mParcelRecycle.invoke(reply); } catch (Throwable ignored) {}
                    }
                }
            }
        }
    }

    private void setSfMode(int idx) { sfTransactInt(SF_TX_SET_MODE, idx); }
    private void releaseSf() { sfTransactInt(SF_TX_SET_MODE, -1); }
    private void setShowRefresh(boolean on) { sfTransactInt(SF_TX_SHOW_REFRESH, on ? 1 : 0); }

    // ---- 系统探测（仅开机做一次） ----
    private boolean detectDisplayModes() {
        Pattern p = Pattern.compile("\\{id=(\\d+),[^}]*fps=(\\d+)");
        for (int tries = 0; tries < 5; tries++) {
            String out = runCapture("dumpsys", "display");
            Map<Integer, Integer> fpsToIdx = new HashMap<>();
            Matcher m = p.matcher(out);
            while (m.find()) {
                int id = Integer.parseInt(m.group(1));
                int fps = Integer.parseInt(m.group(2));
                fpsToIdx.putIfAbsent(fps, id - 1);
            }
            if (!fpsToIdx.isEmpty()) {
                iTouch = fpsToIdx.getOrDefault(touchHz, -1);
                iIdle = fpsToIdx.getOrDefault(idleHz, -1);
                iVideo = fpsToIdx.getOrDefault(videoHz, -1);
                iGame = fpsToIdx.getOrDefault(gameHz, -1);
                iContent = fpsToIdx.getOrDefault(contentHz, -1);
                iRotate = fpsToIdx.getOrDefault(rotateHz, -1);
                if (iTouch >= 0 && iIdle >= 0 && iVideo >= 0 && iGame >= 0 && iContent >= 0 && iRotate >= 0) {
                    return true;
                }
                log("错误：配置的刷新率不受支持（可用：" + fpsToIdx.keySet() + "）");
                return false;
            }
            try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
        }
        return false;
    }

    private void detectHardware() {
        File inputDir = new File("/sys/class/input");
        File[] list = inputDir.listFiles();
        if (list != null) {
            Arrays.sort(list, Comparator.comparing(File::getName));
            for (File f : list) {
                String name = f.getName();
                if (!name.startsWith("event")) continue;
                String devName = readSmallString(new File(f, "device/name")).trim();
                if (devName.isEmpty()) continue;
                File devNode = new File("/dev/input", name);
                if (!devNode.canRead()) continue;
                String low = devName.toLowerCase(Locale.ROOT);
                if (low.contains("touchscreen") || devName.contains("Capacitive")) {
                    touchDevs.add(devNode);
                } else if (volkey == 1 && (devName.equals("gpio-keys") || devName.equals("pmic_resin"))) {
                    keyDevs.add(devNode);
                } else if (low.contains("pwrkey") || low.contains("powerkey")) {
                    pwrDevs.add(devNode);
                }
            }
        }
        File blDir = new File("/sys/class/backlight");
        File[] bls = blDir.listFiles();
        if (bls != null && bls.length > 0) {
            blFile = new File(bls[0], "brightness");
        }
        File g = new File("/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage");
        if (g.canRead()) gpuFile = g;

        File ta = new File("/dev/cpuset/top-app/cgroup.procs");
        if (ta.canRead()) topAppFile = ta;

        // 找视频解码中断号
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/interrupts"))) {
            String l;
            while ((l = br.readLine()) != null) {
                if (l.contains("msm-vidc") || l.contains("iris") || l.contains("venus")) {
                    String[] parts = l.trim().split("\\s+");
                    if (parts.length > 0) {
                        vidcIrq = parts[0].replace(":", "");
                        File vf = new File("/sys/kernel/irq/" + vidcIrq + "/per_cpu_count");
                        if (vf.canRead()) vidcFile = vf;
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    // ---- 零-fork 快速硬件传感器读取 ----
    private boolean isScreenOn() {
        if (blFile == null) return true;
        String s = readSmallString(blFile).trim();
        return !s.equals("0");
    }

    private int readGpuBusy() {
        if (gpuFile == null) return 0;
        String s = readSmallString(gpuFile).trim();
        int v = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') v = v * 10 + (c - '0');
            else break;
        }
        return v;
    }

    private long readVidc() {
        if (vidcFile != null) {
            String s = readSmallString(vidcFile).trim();
            long sum = 0, cur = 0;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c >= '0' && c <= '9') cur = cur * 10 + (c - '0');
                else { sum += cur; cur = 0; }
            }
            return sum + cur;
        }
        return 0;
    }

    private boolean isForegroundGame() {
        if (games.isEmpty() || topAppFile == null) {
            lastFgPkg = "";
            return false;
        }
        String pids = readSmallString(topAppFile);
        if (pids.equals(lastTopAppList)) return lastFgGame;
        lastTopAppList = pids;
        lastFgGame = false;
        lastFgPkg = "";
        int len = pids.length();
        int i = 0;
        while (i < len) {
            while (i < len && pids.charAt(i) <= ' ') i++;
            int start = i;
            while (i < len && pids.charAt(i) > ' ') i++;
            if (start < i) {
                String pid = pids.substring(start, i);
                String cmd = readCmdlinePkg(pid);
                if (!cmd.isEmpty() && !cmd.equals("system_server") && games.contains(cmd)) {
                    lastFgPkg = cmd;
                    lastFgGame = true;
                    return true;
                }
            }
        }
        return false;
    }

    private String readCmdlinePkg(String pid) {
        File f = new File("/proc/" + pid + "/cmdline");
        try (FileInputStream fis = new FileInputStream(f)) {
            int n = fis.read(smallBuf);
            if (n <= 0) return "";
            int end = 0;
            while (end < n && smallBuf[end] != 0 && smallBuf[end] != ':') end++;
            return new String(smallBuf, 0, end, StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return "";
        }
    }

    private String readSmallString(File f) {
        try (FileInputStream fis = new FileInputStream(f)) {
            int n = fis.read(smallBuf);
            if (n <= 0) return "";
            return new String(smallBuf, 0, n, StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return "";
        }
    }

    // ---- 配置、小核绑定与日志 ----
    private void loadConfig() {
        File cf = new File(modDir, "config.conf");
        if (!cf.isFile()) return;
        try (BufferedReader br = new BufferedReader(new FileReader(cf))) {
            String l;
            while ((l = br.readLine()) != null) {
                l = l.trim();
                if (l.isEmpty() || l.startsWith("#")) continue;
                int eq = l.indexOf('=');
                if (eq <= 0) continue;
                String k = l.substring(0, eq).trim();
                String v = l.substring(eq + 1).trim();
                int hash = v.indexOf('#');
                if (hash >= 0) v = v.substring(0, hash).trim();
                if (v.length() >= 2 && ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'")))) {
                    v = v.substring(1, v.length() - 1);
                }
                switch (k) {
                    case "TOUCH_HZ": touchHz = parseInt(v, touchHz); break;
                    case "IDLE_HZ": idleHz = parseInt(v, idleHz); break;
                    case "VIDEO_HZ": videoHz = parseInt(v, videoHz); break;
                    case "GAME_HZ": gameHz = parseInt(v, gameHz); break;
                    case "CONTENT_HZ": contentHz = parseInt(v, contentHz); break;
                    case "ROTATE_HZ": rotateHz = parseInt(v, rotateHz); break;
                    case "ROTATE_SEC": rotateSec = parseInt(v, rotateSec); break;
                    case "ROTATE_DETECT": rotateDetect = parseInt(v, rotateDetect); break;
                    case "IDLE_SEC": idleSec = parseInt(v, idleSec); break;
                    case "CHECK_SEC": checkSec = parseInt(v, checkSec); break;
                    case "OFF_SEC": offSec = parseInt(v, offSec); break;
                    case "GAME_GPU": gameGpu = parseInt(v, gameGpu); break;
                    case "CONTENT_GPU": contentGpu = parseInt(v, contentGpu); break;
                    case "IDLE_REASSERT": idleReassert = parseInt(v, idleReassert); break;
                    case "CPUSET": if (!v.isEmpty()) cpuset = v; break;
                    case "NICE": niceVal = parseInt(v, niceVal); break;
                    case "DEBUG": debug = parseInt(v, debug); break;
                    case "VOLKEY": volkey = parseInt(v, volkey); break;
                    case "SHOW_REFRESH": showRefresh = parseInt(v, showRefresh); break;
                }
            }
        } catch (Throwable ignored) {}
    }

    private void loadGames() {
        File gf = new File(modDir, "games.txt");
        if (!gf.isFile()) return;
        try (BufferedReader br = new BufferedReader(new FileReader(gf))) {
            String l;
            while ((l = br.readLine()) != null) {
                l = l.trim();
                if (l.isEmpty() || l.startsWith("#")) continue;
                int sp = l.indexOf(' ');
                if (sp > 0) l = l.substring(0, sp);
                if (!l.isEmpty()) games.add(l);
            }
        } catch (Throwable ignored) {}
    }

    private void applyProcessScheduling() {
        String pid = String.valueOf(getMyPid());
        if (cpuset != null && !cpuset.isEmpty()) {
            writeTextQuiet(new File("/dev/cpuset/" + cpuset + "/cgroup.procs"), pid);
            writeTextQuiet(new File("/dev/cpuctl/" + cpuset + "/cgroup.procs"), pid);
        }
        try {
            Class<?> proc = Class.forName("android.os.Process");
            proc.getMethod("setThreadPriority", int.class).invoke(null, niceVal);
        } catch (Throwable ignored) {}
    }

    private synchronized void log(String msg) {
        String ts = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
        try (FileWriter fw = new FileWriter(logFile, true)) {
            fw.write(ts + " [vrr-daemon] " + msg + "\n");
        } catch (Throwable ignored) {}
        // 超 300 行自动轮转截断到 150 行
        try {
            if (logFile.length() > 32768) {
                List<String> lines = new ArrayList<>();
                try (BufferedReader br = new BufferedReader(new FileReader(logFile))) {
                    String l;
                    while ((l = br.readLine()) != null) lines.add(l);
                }
                if (lines.size() > 300) {
                    try (FileWriter fw = new FileWriter(logFile, false)) {
                        for (int i = lines.size() - 150; i < lines.size(); i++) fw.write(lines.get(i) + "\n");
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static int getMyPid() {
        try {
            return (Integer) Class.forName("android.os.Process").getMethod("myPid").invoke(null);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static String getProp(String key) {
        try {
            return (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class, String.class).invoke(null, key, "");
        } catch (Throwable t) {
            return "";
        }
    }

    private static String findPidOf(String name) {
        String out = runCapture("pidof", name).trim();
        if (out.isEmpty()) return null;
        int sp = out.indexOf(' ');
        return sp > 0 ? out.substring(0, sp) : out;
    }

    private static String runCapture(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String l;
                while ((l = br.readLine()) != null) sb.append(l).append('\n');
            }
            p.waitFor();
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void runQuiet(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            p.waitFor();
        } catch (Throwable ignored) {}
    }

    private static void writeText(File f, String s) throws IOException {
        try (FileWriter fw = new FileWriter(f, false)) { fw.write(s); }
    }

    private static void writeTextQuiet(File f, String s) {
        try (FileWriter fw = new FileWriter(f, false)) { fw.write(s); } catch (Throwable ignored) {}
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable t) { return def; }
    }

    private static String devNames(List<File> list) {
        if (list.isEmpty()) return "无";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(list.get(i).getName());
        }
        return sb.toString();
    }
}
