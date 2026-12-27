package danpungwifi;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 단풍전용와이파이드라이버(Danpung-Only-WiFidriver) 핫스팟 데몬.
 *
 * 순정 Android Wi-Fi(IWifiManager, HKMC 확장)에 USB 동글 wlan0 으로 차 핫스팟을 직접 켜 달라고 요청하고 지켜본다.
 *   - 부팅 완료 → 무선 프로젝션 기능 확인 → 우리 wlan0 + 순정 HAL 준비 확인
 *   - 순정 Wi-Fi 클라이언트(STA) 끄기, 핫스팟 보안 WPA2-PSK·비밀번호 8~63자 확인
 *   - setWifiApEnabledForConnectivity(null, true) 로 켜고, 다음 부팅에 순정이 먼저 켜지 않게 wifi_ap_on=0
 *   - 감시: 켜는 중(12) 15초 넘게 멈춤 / 켜졌는데(13) hostapd 없음 10초 / 꺼짐(11) 30초 /
 *           켜졌는데 프로젝션 모드(2)가 아님(0) 10초 / 일반 모드(1)인데 연결 기기·프로젝션 없음 20초 / 실패(14) → 껐다 켬
 *   - 무선 AA·CarPlay 가 연결돼 있는 동안(TCP 40515·7000 ESTABLISHED)은 껐다 켜지 않는다.
 *   - AA 깨우기(시동 한 번에 1회): 핫스팟 준비 완료 뒤에도 AA 가 저절로 붙지 않으면 순정 프로젝션 서비스
 *     (phoneprojection, IPPManager)에 connectPP(2=AA, 폰 BT 주소) 를 부탁한다. 안 되면 requestConnectSPP 1회 후 다시 1회.
 *     (콜드 부팅 때 폰이 "핫스팟 없음" 을 받고 포기한 경우를 되살림. 통화·후진 중·이미 연결됨·순정 AA 설정 꺼짐이면 하지 않음)
 *   - 네트워크: eth0 의 192.168.0.x 주소 삭제, 핫스팟이 켜져 있는 동안 ip rule 9780(192.168.0.0/24), 9781(wlan0 대역) → main
 * SSID·비밀번호는 로그에 남기지 않는다.
 *
 * 실행: CLASSPATH=danpungwifi.dex app_process /system/bin danpungwifi.ApDaemon daemon|status
 */
public final class ApDaemon {
    // IWifiManager 상태값 (WifiManager.WIFI_AP_STATE_*)
    static final int AP_DISABLING = 10, AP_DISABLED = 11, AP_ENABLING = 12, AP_ENABLED = 13, AP_FAILED = 14;
    static final int WIFI_DISABLED = 1;
    static final int KEY_MGMT_WPA2_PSK = 4;          // WifiConfiguration.KeyMgmt.WPA2_PSK
    static final String WLAN = "wlan0";
    static final String HAL_LIB = "/system/lib/libhardware_legacy.so";
    static final String[] GATED_MD5 = { "257a8a42268916576a16816219ea929c", "afcf78f5f2109e8e61ccdc26319cf32d" };
    static final String STOP_MARKER = "/dev/.danpungwifi-stop";
    static final String[] PROJECTION_FEATURES = {
        "com.hkmc.software.connectivity.carplay_wireless", "com.hkmc.software.connectivity.androidauto_wireless" };
    static final int[] PROJECTION_PORTS = { 40515, 7000 };
    static final String RULE_LAN = "9780", RULE_WLAN = "9781";

    // 시간 조절(시험용으로 바꿀 수 있게 static)
    static long tickMs = 500, startSettleMs = 0;
    static long enablingStuckMs = 15000, noHostapdMs = 10000, disabledMs = 30000, noProjectionModeMs = 10000,
                idleNormalModeMs = 20000, failedMs = 5000, restartGapMs = 20000, networkEveryMs = 10000;
    static int restartWindowMax = 6; static long restartWindowMs = 600000;
    static int aaMaxConnects = 3;
    // AA 깨우기 시간값
    static long aaServiceWaitMs = 60000, aaServiceSettleMs = 3000, aaRunningSettleMs = 200, aaPhoneWaitMs = 180000,
                aaGraceMissedMs = 500, aaGraceConnectedMs = 2000, aaGraceNewPhoneMs = 10000, aaWatchMs = 30000, aaStockGraceMs = 4000,
                aaNoReactionMs = 12000, aaSppWaitMs = 24000, aaBusyWaitMs = 60000, aaApBackWaitMs = 30000, aaPollMs = 500;
    // 빠른 첫 연결 시도: 폰 준비 신호 뒤 이만큼 있다가(AA 앱이 폰과 버전 확인을 마치게) 요청, 반응을 이만큼 지켜봄
    static long aaEarlyDelayMs = 300, aaEarlyWatchMs = 3000;          // 빠른 시도: 폰에 Wi-Fi 연결 요청까지 가면 보통처럼 aaWatchMs 까지 지켜봄
    static long aaMinLoopMs = 50;                                     // 신호 대기 반복의 최소 간격(줄이 몰릴 때 바인더 호출 폭주 방지)
    static String root = "";                          // 시험용 경로 접두사

    private Object wifiService;
    private final List<Long> restartTimes = new ArrayList<Long>();
    private final List<Long> turnOnTimes = new ArrayList<Long>();
    // 절전 복귀(ACC OFF→ON, 재부팅 없음)와 핫스팟 준비 완료 기록
    private long wakeAt = -1, lastSleepGap = -1, readySeenFor = -1, addressCheckedAt = -1;
    private boolean accStopped;
    private long accOffHandledAt = -1;
    private String lastIfindex = "";
    static long wakeFastMs = 90000;                              // 깨어난 뒤 이 시간 안에는 꺼진 핫스팟을 바로 켠다
    private long hostapdCheckedAt = -1; private boolean hostapdSeen;
    private long lastRestartAt = -1, lastNetworkAt = -1;
    private int lastState = -1; private long stateSince = 0;
    private String lastReason = "";
    private boolean halGated;
    // AA 깨우기: 이번 시동(부팅·시동 켜짐) 주기에 이미 했는가, 지금 진행 중인가, 마지막 결과(상태 표시용)
    private volatile boolean aaWakeCycleDone, aaWakeRunning, accStoppedShared;
    // 동글이 다시 잡혀 핫스팟이 돌아왔을 때 AA 깨우기를 한 번 더(시동 한 번에 aaRewakeMax 번까지)
    private long dongleReturnedAt = -1;                               // 이번 시동 중 동글이 빠졌다 다시 잡힌 때(-1: 없음)
    private long wlanAppearedAt = -1;                                 // 동글 wlan0 이 (다시) 생긴 때
    static long staleStartWaitMs = 3000;                              // 동글이 잡히기 전부터 켜는 중이던 핫스팟: 이만큼 기다려 보고 껐다 켬
    private boolean wlanWasPresent, wlanEverPresent;
    private boolean stateBeforeDongle;                                // 지금 핫스팟 상태(켜는 중)가 동글이 잡히기 전에 시작됨 — 상태가 바뀌면 풀림
    private int aaRewakeCount;
    static int aaRewakeMax = 3;
    static long aaRewakePendingMs = 60000;                            // 동글이 돌아왔는데 빠지기 전 연결이 아직 남아 있으면 이만큼 더 지켜봄
    static long replayWindowMs = 5000, replayMarginMs = 3000;         // 기록기 시작 뒤 이 시간 안에 읽은, 시작보다 3초 넘게 앞선 줄 = 버퍼의 지난 줄
    private volatile boolean aaRewaking;                              // 지금 도는 AA 깨우기가 "다시 깨우기"인가
    private volatile long aaWakeBaselineSeq;                          // 다시 깨우기: 이 순서 번호 앞의 순정 "연결 시작" 줄은 지난 연결의 것
    private volatile String aaWakeResult = "대기";
    // 부팅 완료 때 미리 시작: AA 기록(logcat)과 순정 AA 설정·폰 기록 읽기 → 핫스팟 준비 완료 때 바로 쓸 수 있게
    private volatile AaLogWatcher aaWatcher;
    private volatile Thread aaPrefetchThread;
    private volatile String aaSettingPrefetched;
    private volatile List<String> aaPhonesPrefetched;
    private volatile boolean aaPrefetchDone;

    public static void main(String[] args) {
        String mode = args.length > 0 ? args[0] : "daemon";
        ApDaemon daemon = new ApDaemon();
        try {
            if ("status".equals(mode)) daemon.printStatus();
            else if ("on".equals(mode)) { daemon.connect(); daemon.apEnable(true); }
            else if ("off".equals(mode)) { daemon.connect(); daemon.apEnable(false); }
            else if ("aa-wake".equals(mode)) { daemon.connect(); daemon.aaWakeSequence("수동 실행", true); }
            else { infoEnabled = true; daemon.runDaemon(); }             // 상태 정보 줄은 데몬만 쓴다
        } catch (Throwable error) {
            log("오류로 끝남: " + error);
            System.exit(1);
        }
    }

    // ---------------------------------------------------------------- 기록
    static void log(String text) {
        String time = new SimpleDateFormat("MM-dd HH:mm:ss").format(new Date());
        System.out.println(time + " [ap] up=" + uptimeSeconds() + " " + text);
        System.out.flush();
    }
    static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) { } }
    static long now() { return System.nanoTime() / 1000000L; }
    // 부팅 뒤 지난 초(헤드유닛 시계는 부팅 직후 틀릴 수 있어 시각 대신 이것으로 순서를 본다)
    static String uptimeSeconds() {
        String line = readFirstLine("/proc/uptime");
        if (line.length() == 0) return "?";
        int space = line.indexOf(' ');
        return space > 0 ? line.substring(0, space) : line;
    }
    static long sleepGapMs() {
        try {
            Class<?> clock = Class.forName("android.os.SystemClock");
            long elapsed = (Long) clock.getMethod("elapsedRealtime").invoke(null);
            long awake = (Long) clock.getMethod("uptimeMillis").invoke(null);
            return elapsed - awake;
        } catch (Throwable unavailable) { return -1; }
    }
    // 순정 전원 서비스(IMicomPowerService.getPowerStatus, 트랜잭션 1). 모르면 -1
    //   0 = 켜짐(시동), 6 = 대기(DELAY_MODE: 시동을 끈 뒤나 걸기 전에 헤드유닛만 켜져 있는 상태),
    //   7 = 끄기 직전(PRE_SYSTEM_OFF), 255 = 꺼짐(POWER_OFF). 값 이름은 NEMESIS 엔진음 패키지(VehicleProbe)와 같다
    static final int POWER_ON = 0, POWER_DELAY = 6, POWER_PRE_OFF = 7, POWER_OFF = 255;
    static String powerName(int power) {
        return power == POWER_ON ? "0(켜짐)" : power == POWER_DELAY ? "6(대기)" : power == POWER_PRE_OFF ? "7(끄기 직전)"
             : power == POWER_OFF ? "255(꺼짐)" : power < 0 ? "읽기 실패" : String.valueOf(power);
    }
    static int micomPowerStatus() {
        try {
            Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "com.hkmc.micom.power");
            if (binder == null) return -1;
            Class<?> parcelClass = Class.forName("android.os.Parcel");
            Object request = parcelClass.getMethod("obtain").invoke(null), reply = parcelClass.getMethod("obtain").invoke(null);
            try {
                parcelClass.getMethod("writeInterfaceToken", String.class).invoke(request, "com.hkmc.power.IMicomPowerService");
                Class.forName("android.os.IBinder").getMethod("transact", int.class, parcelClass, parcelClass, int.class).invoke(binder, 1, request, reply, 0);
                parcelClass.getMethod("readException").invoke(reply);
                return (Integer) parcelClass.getMethod("readInt").invoke(reply);
            } finally {
                parcelClass.getMethod("recycle").invoke(request); parcelClass.getMethod("recycle").invoke(reply);
            }
        } catch (Throwable unavailable) { return -1; }
    }
    // 시동(ACC) 꺼짐 판정: 순정 전원값을 보고, 못 읽을 때만 단풍 표시(같은 값을 옮겨 적은 것)를 본다.
    //   0 = 켜짐, 255·7 = 꺼짐. 6(대기)은 시동을 끈 뒤 헤드유닛이 아직 켜져 있는 동안이라 꺼짐으로 본다 — 시동을 걸 때 잠깐 지나가는
    //   값일 수 있어 delayConfirmMs 동안 이어질 때만. "시동을 꺼도 핫스팟 유지" 설정이 켜져 있으면 6 은 이전 판정을 그대로 둔다(2.9.0 까지와 같음).
    //   그 밖(바뀌는 중·읽기 실패)은 이전 판정을 그대로 둔다. 전원값이 바뀌면 데몬 로그에 남긴다
    static boolean accOffDecision;
    static boolean accKnown;                                        // 이번 판정이 실제 값에 근거했는가(아니면 이전 판정 유지)
    static String accSource = "";                                   // 판정 근거(로그용)
    static long delayConfirmMs = 3000;                              // 6(대기)이 이만큼 이어져야 꺼짐으로 본다
    static long delaySince = -1;
    static boolean delayAfterOn;                                    // 이번 6(대기)이 시작될 때 바로 앞의 알려진 값이 0(켜짐)이었는가
    static int lastPowerValue = -2;
    static int lastKnownPower = -1;                                 // 마지막으로 읽은 0·6·7·255 값(바뀌는 중·읽기 실패는 빼고)
    static synchronized boolean accOff() {
        int power = micomPowerStatus();
        if (power != lastPowerValue) {
            if (infoEnabled && lastPowerValue != -2) log("전원값 " + powerName(lastPowerValue) + " → " + powerName(power));
            lastPowerValue = power;
        }
        if (power == POWER_ON || power == POWER_PRE_OFF || power == POWER_OFF) delaySince = -1;   // 6 사이에 끼어든 2·읽기 실패는 6 이 이어진 것으로 봄
        int knownBefore = lastKnownPower;
        if (power == POWER_ON || power == POWER_DELAY || power == POWER_PRE_OFF || power == POWER_OFF) lastKnownPower = power;
        accKnown = true;
        if (power == POWER_OFF || power == POWER_PRE_OFF) { accSource = "전원값 " + powerName(power); return accOffDecision = true; }
        if (power == POWER_ON) { accSource = "전원값 " + powerName(power); return accOffDecision = false; }
        if (power == POWER_DELAY) {
            if (settingValue("keep-hotspot", "0").equals("1")) { accSource = "전원값 6(대기) — 핫스팟 유지 설정, 이전 판정 유지"; accKnown = false; return accOffDecision; }
            long time = now();
            // 6 이 시작된 순간에 한 번만 정한다: 바로 앞의 알려진 값이 0(켜짐)이면 잠깐 지나가는 값인지 기다려 보고,
            // 부팅 직후 처음 읽은 값이 6 이거나 7·255 다음의 6 이면 바로 대기로 본다(0 과 6 사이, 6 과 6 사이의 2·읽기 실패는 건너뜀)
            if (delaySince < 0) { delaySince = time; delayAfterOn = knownBefore == POWER_ON; }
            if (!delayAfterOn || time - delaySince >= delayConfirmMs) { accSource = "전원값 6(대기)"; return accOffDecision = true; }
            accSource = "전원값 6(대기 확인 중)"; accKnown = false; return accOffDecision;
        }
        if (power < 0) {                                            // 전원 서비스를 못 읽을 때만 단풍 표시
            String danpungMark = getprop("sys.danpung.accstop");
            if ("1".equals(danpungMark)) { accSource = "단풍 표시 1"; return accOffDecision = true; }
            if ("0".equals(danpungMark)) { accSource = "단풍 표시 0"; return accOffDecision = false; }
            accSource = "알 수 없음(이전 판정 유지)";
        } else accSource = "전원값 " + power + "(바뀌는 중, 이전 판정 유지)";
        accKnown = false;
        return accOffDecision;
    }
    static boolean stopRequested() { return new File(root + STOP_MARKER).exists(); }

    // ---------------------------------------------------------------- 순정 Wi-Fi 서비스
    void connect() throws Exception {
        Class<?> serviceManager = Class.forName("android.os.ServiceManager");
        Object binder = serviceManager.getMethod("getService", String.class).invoke(null, "wifi");
        if (binder == null) throw new IllegalStateException("wifi 서비스 없음");
        Class<?> stub = Class.forName("android.net.wifi.IWifiManager$Stub");
        wifiService = stub.getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder);
    }
    Method method(String name, int parameterCount) {
        Method fallback = null;
        for (Method candidate : wifiService.getClass().getMethods()) {
            if (!candidate.getName().equals(name) || candidate.getParameterTypes().length != parameterCount) continue;
            Class<?>[] types = candidate.getParameterTypes();
            // 핫스팟 켜기/끄기는 (WifiConfiguration, boolean) 모양을 먼저 고른다(같은 이름·개수의 다른 오버로드 대비)
            if (parameterCount == 2 && types[1] == boolean.class && types[0].getName().endsWith("WifiConfiguration")) return candidate;
            if (fallback == null) fallback = candidate;
        }
        return fallback;
    }
    Object call(String name, Object... values) throws Exception {
        Method target = method(name, values.length);
        if (target == null) throw new NoSuchMethodException(name);
        return target.invoke(wifiService, values);
    }
    int intCall(String name) {
        try { Object value = call(name); return value instanceof Integer ? (Integer) value : -1; }
        catch (Throwable unavailable) { return -1; }
    }
    int apState() { return intCall("getWifiApEnabledState"); }
    int apMode() { return intCall("getWifiApMode"); }          // HKMC: 0 없음, 1 일반, 2 프로젝션(Connectivity)
    int wifiState() { return intCall("getWifiEnabledState"); }

    void apEnable(boolean enable) throws Exception {
        if (method("setWifiApEnabledForConnectivity", 2) != null) call("setWifiApEnabledForConnectivity", null, enable);
        else call("setWifiApEnabled", null, enable);           // HKMC 확장이 없으면 표준 호출
    }

    // ---------------------------------------------------------------- 셸·파일
    static long execTimeoutMs = 15000;
    // 외부 명령 실행. 출력은 따로 읽고, 정해진 시간(15초)이 지나면 기다리지 않고 프로세스를 끝낸 뒤 돌아온다
    // (system_server 가 바쁠 때 settings 등이 멈춰도 데몬 전체가 멈추지 않게. 자식이 남아 출력 통로를 잡고 있어도 막히지 않음)
    static String exec(String... command) {
        final Process process;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            process.getOutputStream().close();
        } catch (Exception failed) { return ""; }
        final StringBuffer output = new StringBuffer();
        Thread reader = new Thread() { public void run() {
            try {
                BufferedReader lines = new BufferedReader(new InputStreamReader(process.getInputStream()), 1024);
                try { String line; while ((line = lines.readLine()) != null) output.append(line).append('\n'); }
                finally { lines.close(); }
                process.waitFor();
            } catch (Exception ignored) { }
        } };
        reader.setDaemon(true);
        reader.start();
        try { reader.join(execTimeoutMs); } catch (InterruptedException ignored) { }
        if (reader.isAlive()) log("명령이 " + (execTimeoutMs / 1000) + "초 안에 끝나지 않아 중단: " + command[0] + (command.length > 1 ? " " + command[1] : ""));
        process.destroy();
        return output.toString();
    }
    // 결과가 필요 없는 명령(settings put 등)은 따로 돌려 기다리지 않는다
    static void execLater(final String... command) {
        Thread worker = new Thread() { public void run() { exec(command); } };
        worker.setDaemon(true); worker.start();
    }
    static String readFirstLine(String path) {
        try { BufferedReader reader = new BufferedReader(new FileReader(root + path), 128);
              try { String line = reader.readLine(); return line == null ? "" : line.trim(); } finally { reader.close(); } }
        catch (Exception unreadable) { return ""; }
    }
    // 작은 /proc·/sys 파일 전체(없거나 못 읽으면 "")
    static String readText(String path) {
        try { BufferedReader reader = new BufferedReader(new FileReader(root + path), 4096);
              try { StringBuilder text = new StringBuilder(); String line;
                    while ((line = reader.readLine()) != null) text.append(line).append('\n');
                    return text.toString(); } finally { reader.close(); } }
        catch (Exception unreadable) { return ""; }
    }
    // "key" 바로 뒤의 정수(앞 공백·부호 허용). 없으면 fallback
    static long numberAfter(String text, String key, long fallback) {
        int at = text.indexOf(key);
        if (at < 0) return fallback;
        int index = at + key.length();
        while (index < text.length() && text.charAt(index) == ' ') index++;
        int start = index;
        if (index < text.length() && text.charAt(index) == '-') index++;
        while (index < text.length() && Character.isDigit(text.charAt(index))) index++;
        try { return Long.parseLong(text.substring(start, index)); } catch (Exception notNumber) { return fallback; }
    }
    static String valueAfter(String text, String key) {
        int at = text.indexOf(key);
        if (at < 0) return "";
        int end = text.indexOf('\n', at);
        return text.substring(at + key.length(), end < 0 ? text.length() : end).trim();
    }
    // 커널 시각(부팅 뒤, 깊은 잠 제외 — dmesg 시각과 같은 기준). 못 읽으면 -1
    static long kernelNowMs() {
        try { return (Long) Class.forName("android.os.SystemClock").getMethod("uptimeMillis").invoke(null); }
        catch (Throwable unavailable) { return -1; }
    }
    static String getprop(String key) {
        try { Class<?> props = Class.forName("android.os.SystemProperties");
              return (String) props.getMethod("get", String.class, String.class).invoke(null, key, ""); }
        catch (Throwable unavailable) { return exec("getprop", key).trim(); }
    }
    static String md5(String path) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            InputStream input = new FileInputStream(root + path);
            try { byte[] buffer = new byte[8192]; int count;
                  while ((count = input.read(buffer)) > 0) digest.update(buffer, 0, count); } finally { input.close(); }
            StringBuilder hex = new StringBuilder();
            for (byte value : digest.digest()) hex.append(String.format("%02x", value & 0xff));
            return hex.toString();
        } catch (Exception unreadable) { return ""; }
    }

    // 패키지의 동글 드라이버(USB 드라이버 이름 = /proc/net 폴더 이름) — wifi.sh 의 all_modules 와 같게
    static final String[] OUR_DRIVERS = { "rtl8851bu", "rtl88x2bu", "rtl8852bu", "rtl8812au", "rtl8821cu", "rtl8821au", "rtl8852au", "rtl8852cu", "rtl8814au" };
    // 우리 드라이버의 wlan0 인가
    static boolean ourWlan() {
        File device = new File(root + "/sys/class/net/" + WLAN);
        if (!device.exists()) return false;
        for (String driverName : OUR_DRIVERS) if (new File(root + "/proc/net/" + driverName + "/" + WLAN).exists()) return true;
        return false;
    }
    // 순정 HAL 이 동글을 드라이버로 보는가: 게이트가 걸린 라이브러리, 또는 대역 bcmdhd 가 첫 줄 + wlan.driver.status=ok
    boolean halReady() {
        if (halGated) return true;
        String first = readFirstLine("/proc/modules");
        return first.startsWith("bcmdhd ") && "ok".equals(getprop("wlan.driver.status"));
    }
    static boolean hostapdRunning() {
        File[] processes = new File(root + "/proc").listFiles();
        if (processes == null) return false;
        for (File process : processes) {
            String name = process.getName();
            if (name.length() == 0 || !Character.isDigit(name.charAt(0))) continue;
            String comm = readFirstLine("/proc/" + name + "/comm");
            if (comm.startsWith("hostapd") && !comm.startsWith("hostapd_cli")) return true;
        }
        return false;
    }
    // 무선 AA(40515)·CarPlay(7000) 연결이 살아 있는가
    static boolean projectionActive() { return projectionConnection() != null; }
    // 무선 AA TCP 연결(ESTABLISHED, 루프백 제외)의 로컬·원격 주소와 inode 를 한 줄로. 없으면 null — 다시 붙으면 값이 바뀐다
    static String projectionConnection() {
        StringBuilder found = null;
        for (String table : new String[] { "/proc/net/tcp", "/proc/net/tcp6" }) {
            try {
                BufferedReader reader = new BufferedReader(new FileReader(root + table));
                try {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        String[] fields = line.trim().split("\\s+");
                        if (fields.length < 4 || !"01".equals(fields[3])) continue;       // ESTABLISHED
                        if (isLoopback(fields[2])) continue;                                // 헤드유닛 안쪽(127.x, ::1) 연결은 제외
                        for (int column = 1; column <= 2; column++) {          // 로컬·원격 포트 모두
                            int colon = fields[column].lastIndexOf(':');
                            if (colon < 0) continue;
                            int port = Integer.parseInt(fields[column].substring(colon + 1), 16);
                            boolean projectionPort = false;
                            for (int candidatePort : PROJECTION_PORTS) if (port == candidatePort) { projectionPort = true; break; }
                            if (!projectionPort) continue;
                            String identity = fields[1] + ">" + fields[2] + (fields.length > 9 ? "#" + fields[9] : "");
                            if (found == null) found = new StringBuilder(identity); else found.append(' ').append(identity);
                            break;
                        }
                    }
                } finally { reader.close(); }
            } catch (Exception unreadable) { }
        }
        return found == null ? null : found.toString();
    }
    // /proc/net/tcp(6) 의 "주소:포트" 16진 값이 루프백인가 (IPv4 는 바이트가 거꾸로 적힘: 127.0.0.1 → 0100007F)
    static boolean isLoopback(String addressAndPort) {
        int colon = addressAndPort.indexOf(':');
        String address = (colon < 0 ? addressAndPort : addressAndPort.substring(0, colon)).toUpperCase();
        if (address.length() == 8) return address.endsWith("7F");
        if (address.length() == 32) {
            if (address.equals("00000000000000000000000001000000")) return true;                 // ::1
            return address.startsWith("0000000000000000FFFF0000") && address.endsWith("7F");      // ::ffff:127.x
        }
        return false;
    }
    // 핫스팟에 붙은 기기 수(dnsmasq 임대 기록)
    static int clientCount() {
        int count = 0;
        for (String leases : new String[] { "/data/misc/dhcp/dnsmasq.leases", "/data/misc/dnsmasq/dnsmasq.leases" }) {
            try { BufferedReader reader = new BufferedReader(new FileReader(root + leases), 256);
                  try { String line; while ((line = reader.readLine()) != null) if (line.trim().length() > 0) count++; } finally { reader.close(); } }
            catch (Exception unreadable) { }
        }
        return count;
    }
    // 1 있음, 0 없음, -1 모름. 패키지 서비스(바인더)로 바로 묻고, 안 될 때만 느린 pm 명령을 쓴다
    static int projectionFeature() {
        try {
            Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "package");
            if (binder != null) {
                Object packageManager = Class.forName("android.content.pm.IPackageManager$Stub")
                        .getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder);
                Method hasFeature = packageManager.getClass().getMethod("hasSystemFeature", String.class);
                for (String feature : PROJECTION_FEATURES) if (Boolean.TRUE.equals(hasFeature.invoke(packageManager, feature))) return 1;
                return 0;
            }
        } catch (Throwable binderFailed) { }
        String features = exec("pm", "list", "features");
        if (features.indexOf("feature:") < 0) return -1;
        for (String feature : PROJECTION_FEATURES) if (features.contains(feature)) return 1;
        return 0;
    }

    // ---------------------------------------------------------------- 준비 단계
    void stationOff() {
        int state = wifiState();
        if (state != WIFI_DISABLED && state != -1) {
            try {
                call("setWifiEnabled", false); log("순정 Wi-Fi 클라이언트(STA) 끔 (상태 " + state + ")");
                long offStart = now();
                while (wifiState() != WIFI_DISABLED && now() - offStart < 5000) sleep(200);
            }
            catch (Throwable failed) { log("STA 끄기 실패: " + failed); }
        }
        execLater("settings", "put", "global", "wifi_on", "0");
    }
    // 핫스팟 보안: WPA2-PSK, 비밀번호 8~63자. 고친 경우에만 저장(값은 남기지 않음)
    void ensureWpa2() {
        try {
            Object config = call("getWifiApConfiguration");
            if (config == null) { log("핫스팟 설정 없음 — 보안 확인 건너뜀"); return; }
            Field keyField = config.getClass().getField("allowedKeyManagement");
            Field pskField = config.getClass().getField("preSharedKey");
            BitSet keyManagement = (BitSet) keyField.get(config);
            String psk = (String) pskField.get(config);
            boolean wpa2 = keyManagement != null && keyManagement.get(KEY_MGMT_WPA2_PSK);
            boolean pskValid = psk != null && psk.length() >= 8 && psk.length() <= 63;
            if (wpa2 && pskValid) { log("핫스팟 보안 확인: WPA2-PSK, 비밀번호 길이 정상"); return; }
            BitSet fixed = new BitSet(); fixed.set(KEY_MGMT_WPA2_PSK);
            keyField.set(config, fixed);
            if (!pskValid) pskField.set(config, randomKey(10));
            call("setWifiApConfiguration", config);
            int stateNow = apState();
            log("핫스팟 보안을 WPA2-PSK 로 고쳐 저장" + (pskValid ? "" : " + 새 비밀번호 10자(순정 핫스팟 설정 화면에서 확인)")
                    + (stateNow == AP_ENABLED || stateNow == AP_ENABLING ? " — 이미 켜진 핫스팟에는 다음에 다시 켤 때 반영" : ""));
        } catch (Throwable failed) { log("핫스팟 보안 확인 실패: " + failed); }
    }
    // 저장된 핫스팟 설정을 프로젝션 모드(HKMC: apMode=2, vendorSpecific)로 미리 맞춰 둔다.
    // 단풍은 순정 핫스팟으로 붙을 때 이 값이 비어 있으면 저장한 뒤 핫스팟을 한 번 껐다 켜는데(부팅 직후 AA 연결을 흔듦), 미리 맞춰 두면 그러지 않는다
    static final String PROJECTION_VENDOR_SPECIFIC = "0000020021";
    void presetProjectionMode() {
        try {
            Object config = call("getWifiApConfiguration");
            if (config == null) return;
            Field modeField, vendorField;
            try { modeField = config.getClass().getField("apMode"); vendorField = config.getClass().getField("vendorSpecific"); }
            catch (NoSuchFieldException notHkmc) { return; }                 // HKMC 확장이 없는 설정이면 손대지 않음
            boolean modeWrong = modeField.getType() == int.class && modeField.getInt(config) != 2;
            Object vendorValue = vendorField.get(config);
            boolean vendorEmpty = vendorField.getType() == String.class && (vendorValue == null || ((String) vendorValue).length() == 0);
            if (!modeWrong && !vendorEmpty) return;
            if (modeWrong) modeField.setInt(config, 2);
            if (vendorEmpty) vendorField.set(config, PROJECTION_VENDOR_SPECIFIC);
            call("setWifiApConfiguration", config);
            log("핫스팟 설정을 프로젝션 모드로 미리 저장" + (modeWrong ? " apMode=2" : "") + (vendorEmpty ? " vendorSpecific" : "") + " (단풍이 부팅 뒤 핫스팟을 껐다 켜지 않게)");
        } catch (Throwable failed) { log("프로젝션 모드 미리 저장 실패(계속): " + rootCause(failed)); }
    }
    static String randomKey(int length) {
        String letters = "abcdefghjkmnpqrstuvwxyz23456789";
        SecureRandom random = new SecureRandom(); StringBuilder key = new StringBuilder();
        for (int index = 0; index < length; index++) key.append(letters.charAt(random.nextInt(letters.length())));
        return key.toString();
    }

    // ---------------------------------------------------------------- 네트워크
    void network(boolean apOn) {
        String wlanSubnet = subnet(exec("ip", "-4", "addr", "show", "dev", WLAN));
        if (apOn && "192.168.0.0/24".equals(wlanSubnet)) {
            String eth = exec("ip", "-4", "addr", "show", "dev", "eth0");
            for (String word : eth.split("\\s+")) {
                if (word.startsWith("192.168.0.") && word.contains("/")) {
                    exec("ip", "addr", "del", word, "dev", "eth0");
                    log("eth0 의 " + word + " 삭제(핫스팟 대역과 겹침)");
                }
            }
        }
        String rules = "\n" + exec("ip", "rule");                    // 줄 시작에서 "9780:" 을 찾는다(19780: 등과 헷갈리지 않게)
        if (apOn) {
            if (!rules.contains("\n" + RULE_LAN + ":")) exec("ip", "rule", "add", "pref", RULE_LAN, "to", "192.168.0.0/24", "lookup", "main");
            if (wlanSubnet != null && !wlanSubnet.equals("192.168.0.0/24") && !rules.contains("\n" + RULE_WLAN + ":"))
                exec("ip", "rule", "add", "pref", RULE_WLAN, "to", wlanSubnet, "lookup", "main");
        } else {
            if (rules.contains("\n" + RULE_LAN + ":")) exec("ip", "rule", "del", "pref", RULE_LAN);
            if (rules.contains("\n" + RULE_WLAN + ":")) exec("ip", "rule", "del", "pref", RULE_WLAN);
        }
    }
    static String subnet(String addressOutput) {
        for (String word : addressOutput.split("\\s+")) {
            int slash = word.indexOf('/');
            if (slash < 0 || !Character.isDigit(word.charAt(0))) continue;
            try {
                String[] parts = word.substring(0, slash).split("\\.");
                int prefix = Integer.parseInt(word.substring(slash + 1));
                if (parts.length != 4 || prefix < 8 || prefix > 30) continue;
                long address = 0; for (String part : parts) address = address * 256 + Integer.parseInt(part);
                long mask = (0xffffffffL << (32 - prefix)) & 0xffffffffL; long network = address & mask;
                return ((network >> 24) & 255) + "." + ((network >> 16) & 255) + "." + ((network >> 8) & 255) + "." + (network & 255) + "/" + prefix;
            } catch (Exception notAddress) { }
        }
        return null;
    }

    // ---------------------------------------------------------------- 껐다 켜기
    // 껐다 켜도 되는가: 안 되면 이유, 되면 null
    String restartBlocker(long time) {
        if (projectionActive()) return "무선 프로젝션 연결 중";
        if (lastRestartAt >= 0 && time - lastRestartAt < restartGapMs) return "직전 켜기 뒤 " + (restartGapMs / 1000) + "초 안";
        while (!restartTimes.isEmpty() && time - restartTimes.get(0) > restartWindowMs) restartTimes.remove(0);
        if (restartTimes.size() >= restartWindowMax) return (restartWindowMs / 60000) + "분에 " + restartWindowMax + "번 넘음";
        return null;
    }
    void restart(String reason) { restart(reason, false); }
    // urgent: wlan0 이 새로 생긴 경우처럼 예전 핫스팟이 확실히 못 쓰는 상태 — 간격·횟수 제한 없이(프로젝션 중이면 여전히 보류)
    void restart(String reason, boolean urgent) {
        long time = now();
        if (accOff()) return;
        String blocker = urgent ? (projectionActive() ? "무선 프로젝션 연결 중" : null) : restartBlocker(time);
        if (blocker != null) {
            String key = reason + "/" + blocker;
            if (!key.equals(lastReason)) log("껐다 켜기 보류(" + reason + "): " + blocker);
            lastReason = key; return;
        }
        lastReason = reason; lastRestartAt = time;
        if (!urgent) restartTimes.add(time);
        log("핫스팟 껐다 켬: " + reason);
        putInfo("state-hotspot", "다시 켜는 중 — " + reason);
        try {
            apEnable(false);
            sleep(2000);
            if (!halGated) {
                // 대역 bcmdhd 방식: 순정이 끌 때 bcmdhd 를 내린다. 내려간 것(최대 3초)을 본 뒤, 서비스가 다시 올릴 때까지(최대 15초) 기다려 켠다
                long downStart = now();
                while (halReady() && now() - downStart < 3000) sleep(300);
                long waitStart = now();
                while (!halReady() && now() - waitStart < 15000) { if (accOff()) break; sleep(500); }
            }
            if (accOff()) { log("껐다 켜는 중 시동 꺼짐 — 켜지 않음"); stateSince = now(); stateBeforeDongle = false; return; }
            apEnable(true);
        }
        catch (Throwable failed) { log("껐다 켜기 실패: " + failed); }
        execLater("settings", "put", "global", "wifi_ap_on", "0");
        stateSince = now(); stateBeforeDongle = false;            // 이제 켜는 중인 핫스팟은 데몬이 동글이 있을 때 켠 것
    }
    // 처음 켜기 전에 wlan0 을 한 번 올렸다 내린다(동글 펌웨어를 깨워 hostapd 시작을 빠르게)
    void linkToggle() {
        exec("ip", "link", "set", "wlan0", "up"); sleep(400);
        exec("ip", "link", "set", "wlan0", "down"); sleep(200);
    }
    boolean turnOn(String reason) { return turnOn(reason, false); }
    // urgent: 부팅·시동 켜짐·절전 복귀 — 간격·횟수 제한 없이 켠다(시동을 자주 껐다 켜도 막히지 않게). 실제로 켰으면 true
    boolean turnOn(String reason, boolean urgent) {
        long time = now();
        if (accOff()) return false;                                        // 시동이 꺼져 있으면 켜지 않는다
        if (!urgent) {
            if (lastRestartAt >= 0 && time - lastRestartAt < restartGapMs) return false;
            while (!turnOnTimes.isEmpty() && time - turnOnTimes.get(0) > restartWindowMs) turnOnTimes.remove(0);
            if (turnOnTimes.size() >= restartWindowMax) {
                if (!"turn-on-limit".equals(lastReason)) log("켜기 보류: " + (restartWindowMs / 60000) + "분에 " + restartWindowMax + "번 넘음");
                lastReason = "turn-on-limit"; return false;
            }
            turnOnTimes.add(time);
        }
        lastRestartAt = time;
        log("핫스팟 켬: " + reason);
        putInfo("state-hotspot", "켜는 중 — " + reason);
        try { apEnable(true); } catch (Throwable failed) { log("켜기 실패: " + failed); }
        execLater("settings", "put", "global", "wifi_ap_on", "0");
        stateSince = now(); stateBeforeDongle = false;            // 이제 켜는 중인 핫스팟은 데몬이 동글이 있을 때 켠 것
        return true;
    }

    // ---------------------------------------------------------------- 데몬
    void runDaemon() throws Exception {
        log("시작");
        // 부팅 완료 직후 바로 시작한다(고정 대기 없이 짧게 확인하며 기다림)
        boolean bootLogged = false;
        while (!"1".equals(getprop("sys.boot_completed"))) {
            if (!bootLogged) { log("부팅 완료를 기다림"); bootLogged = true; }
            if (stopRequested()) return; sleep(500);
        }
        while (true) { try { connect(); break; } catch (Throwable missing) { if (stopRequested()) return; sleep(500); } }
        log("부팅 완료 + 순정 Wi-Fi 서비스 연결");
        refreshSettings();
        putInfo("state-aa", "휴대폰 연결을 기다리는 중");
        startAaPrefetch();
        int feature = projectionFeature();
        boolean featureLogged = false;
        while (feature == 0) {                                         // 없다고 확인될 때만 기다리고, 모르면 막지 않는다
            if (!featureLogged) { log("순정 무선 프로젝션 기능(CarPlay/AA 무선)이 없음 — 생길 때까지 기다림"); featureLogged = true; }
            if (stopRequested()) return; sleep(10000);
            feature = projectionFeature();
        }
        if (feature < 0) log("무선 프로젝션 기능을 확인하지 못함 — 그대로 진행");
        halGated = isGated();
        log("순정 HAL: " + (halGated ? "게이트 적용됨" : "게이트 없음(대역 bcmdhd 방식)"));
        boolean waitLogged = false;
        long gateCheckedAt = now();
        boolean dongleWaited = !ourWlan();                             // 기다림을 시작할 때 동글이 없었나
        long dongleSeenAt = -1;                                        // 기다리다 동글이 처음 잡힌 때
        int stateWhenDongleSeen = -1;                                  // 그때의 핫스팟 상태
        while (!(ourWlan() && halReady())) {
            if (!waitLogged) { log("동글 wlan0 과 순정 HAL 준비를 기다림"); waitLogged = true; putInfo("state-hotspot", "동글과 순정 Wi-Fi 준비를 기다리는 중"); }
            if (stopRequested()) return;
            if (!halGated && now() - gateCheckedAt >= 10000) { halGated = isGated(); gateCheckedAt = now(); }   // md5 는 10초에 한 번만
            sleep(500);
            if (dongleWaited && dongleSeenAt < 0 && ourWlan()) { dongleSeenAt = now(); stateWhenDongleSeen = apState(); }
        }
        if (dongleWaited && dongleSeenAt < 0) { dongleSeenAt = now(); stateWhenDongleSeen = apState(); }
        if (startSettleMs > 0) sleep(startSettleMs);
        boolean accLogged = false;
        accStopped = accOff();
        log("시동 상태: " + (accStopped ? "꺼짐" : "켜짐") + " (" + accSource + ")");
        while (accOff()) {                                             // 시동이 꺼진 채 켜진 경우(원격 등)는 켜질 때까지 기다림
            if (!accLogged) { log("시동 꺼짐 — 시동이 켜지면 핫스팟을 켬"); accLogged = true; putInfo("state-hotspot", "시동 꺼짐 — 시동이 켜지면 켭니다"); }
            if (stopRequested()) return; sleep(500);
        }
        stationOff();
        ensureWpa2();
        presetProjectionMode();
        int state = apState();
        accStopped = false; accStoppedShared = false;
        if (state != AP_ENABLED && state != AP_ENABLING) { linkToggle(); turnOn("부팅 후 시작(상태 " + state + ")", true); }
        else execLater("settings", "put", "global", "wifi_ap_on", "0");
        lastState = apState(); stateSince = now(); lastSleepGap = sleepGapMs();
        wlanWasPresent = ourWlan(); wlanEverPresent = true;              // 기다림 단계를 지났으니 동글은 한 번은 잡혔다
        if (dongleWaited) wlanAppearedAt = dongleSeenAt;                 // 데몬이 기다리는 동안 동글이 잡힘(처음부터 있던 동글은 "새로 잡힘"이 아님)
        stateBeforeDongle = dongleWaited && state == AP_ENABLING && stateWhenDongleSeen == AP_ENABLING && lastState == AP_ENABLING;   // 순정이 동글보다 먼저 켜기 시작
        lastIfindex = readFirstLine("/sys/class/net/" + WLAN + "/ifindex");

        while (!stopRequested()) {
            sleep(tickMs);
            try { tick(); } catch (Throwable unexpected) { log("감시 중 오류(계속): " + unexpected); sleep(5000); }
            writeSnapshot();
        }
        log("패키지 삭제 진행 — 끝냄");
    }

    // 감시 한 바퀴
    void tick() {
        int state;
        {
            long time = now();
            state = apState();
            if (state == -1) {                                          // system_server 가 다시 떠서 연결이 끊겼을 수 있다
                try { connect(); state = apState(); } catch (Throwable missing) { }
                if (state == -1) return;
            }
            // 절전 복귀 감지: 깊은 잠 시간이 늘었거나, 단풍이 알려 주는 ACC 정지가 풀림
            long sleepGap = sleepGapMs();
            if (sleepGap >= 0) {
                if (lastSleepGap >= 0 && sleepGap - lastSleepGap > 3000) { wakeAt = time; aaWakeCycleDone = false; aaRewakeCount = 0; linkDumps = 0; linkDrops = 0; log("절전에서 깨어남(잠든 시간 " + ((sleepGap - lastSleepGap) / 1000) + "초) — 핫스팟을 바로 확인"); }
                lastSleepGap = sleepGap;
            }
            refreshSettings();
            boolean accNow = accOff();
            if (accNow != accStopped) {
                accStopped = accNow; accStoppedShared = accNow;
                if (accNow) {
                    log("시동 꺼짐(" + accSource + ") — 핫스팟 끔(시동이 켜지면 바로 다시 켬)"); accOffHandledAt = -1; network(false);
                    putInfo("state-hotspot", "시동 꺼짐 — 꺼 둠"); putInfo("state-aa", "시동 꺼짐");
                    AaLogWatcher logWatcher = aaWatcher; if (logWatcher != null) logWatcher.stopSoon(30000);
                } else {
                    wakeAt = time; aaWakeCycleDone = false; linkDrops = 0; aaRewakeCount = 0; linkDumps = 0;
                    log("시동 켜짐(" + accSource + ") — 핫스팟을 바로 켬");
                    putInfo("state-aa", "휴대폰 연결을 기다리는 중");
                    ensureLogWatcher().linkOnly = false;              // 다시 붙는 과정부터 기록
                }
            }
            trackLink(time, state);
            AaLogWatcher logWatcher = aaWatcher;
            // "끊김 원인 기록" 설정이 꺼져 있으면 연결이 자리 잡은 뒤(끊김 원인만 보는 단계)에는 기록을 다시 켜거나 이어 가지 않는다
            boolean linkLogOn = settingOn("link-log");
            if (!accStopped && state == AP_ENABLED && (logWatcher == null || !logWatcher.running) && (linkLogOn || !linkActive)
                    && (logWatcherStartedAt < 0 || time - logWatcherStartedAt >= 60000)) {   // 기록이 멈췄으면 다시 켬(1분에 한 번까지)
                logWatcherStartedAt = time; logWatcher = ensureLogWatcher(); logWatcher.linkOnly = linkActive;
            }
            if (!accStopped && logWatcher != null && logWatcher.running && (linkActive || aaWakeRunning || state == AP_ENABLED)) {
                if (linkLogOn || !logWatcher.linkOnly) logWatcher.keepAlive(aaLogKeepMs);   // 시동이 켜져 있는 동안 끊김 원인 기록을 이어 감
                else logWatcher.stopSoon(0);
            }
            if (accStopped) {
                // 꺼져 있는 동안 계속 확인: 끄기가 실패했거나 누가 다시 켰으면 5초 간격으로 다시 끈다
                if ((state == AP_ENABLED || state == AP_ENABLING || state == AP_FAILED)
                        && (accOffHandledAt < 0 || time - accOffHandledAt >= 5000)) {
                    accOffHandledAt = time;
                    try { apEnable(false); } catch (Throwable failed) { log("핫스팟 끄기 실패(다시 시도): " + failed); }
                    execLater("settings", "put", "global", "wifi_ap_on", "0");
                }
                return;                                                 // 시동이 꺼져 있는 동안에는 켜지 않는다
            }
            boolean justWoke = wakeAt >= 0 && time - wakeAt < wakeFastMs;
            int mode = apMode();
            if (state != lastState) {
                log("핫스팟 상태 " + lastState + " → " + state + (mode >= 0 ? " (모드 " + mode + ")" : ""));
                lastState = state; stateSince = time; hostapdCheckedAt = -1; stateBeforeDongle = false;
                lastNetworkAt = -1;                                     // 켜지거나 꺼지면 경로 규칙을 바로 맞춘다
            }
            long held = time - stateSince;
            boolean wlan = ourWlan();
            if (wlan && !wlanWasPresent) {
                wlanAppearedAt = time;
                if (wlanEverPresent) dongleReturnedAt = time;           // 동글이 빠졌다 다시 잡힘
            }
            wlanWasPresent = wlan; if (wlan) wlanEverPresent = true;
            if (lastNetworkAt < 0 || time - lastNetworkAt >= networkEveryMs) { network(state == AP_ENABLED); lastNetworkAt = time; }
            if (!wlan) return;                                          // 동글이 없으면 손대지 않는다
            if (!halGated && !halReady()) return;                       // 대역 bcmdhd 가 다시 올라올 때까지
            // 동글이 다시 잡혀 wlan0 이 새로 생겼는데(절전 복귀 등) 핫스팟은 예전 것으로 "켜짐"이면 바로 껐다 켠다
            String ifindex = readFirstLine("/sys/class/net/" + WLAN + "/ifindex");
            boolean wlanRenewed = lastIfindex.length() > 0 && ifindex.length() > 0 && !ifindex.equals(lastIfindex);
            if (ifindex.length() > 0) lastIfindex = ifindex;
            if (wlanRenewed) dongleReturnedAt = time;                   // 틱 사이에 빠졌다 다시 잡혀 "없음"을 못 본 경우
            if (wlanRenewed && (state == AP_ENABLED || state == AP_ENABLING)) { restart("wlan0 이 새로 생김(동글 다시 잡힘)", true); return; }
            // 복구(멈춤·실패·모드 풀림·오래 꺼짐)는 "핫스팟 자동 복구" 설정이 켜져 있을 때만. 부팅·시동 켜짐·절전 복귀 때 켜기는 늘 한다
            String repairReason = null;
            boolean repairByTurnOn = false;
            boolean startedBeforeDongle = (state == AP_ENABLING || state == AP_FAILED) && wlanAppearedAt >= 0
                    && (wlanAppearedAt > stateSince || stateBeforeDongle)
                    && time - wlanAppearedAt >= staleStartWaitMs;     // 동글 wlan0 이 생기기 전에 시작된 켜기는 끝나지 않는다
            if (startedBeforeDongle) repairReason = "동글이 잡히기 전부터 " + (state == AP_ENABLING ? "켜는 중" : "실패 상태") + "이던 핫스팟";
            else if (state == AP_ENABLING && held > enablingStuckMs) repairReason = "켜는 중에 멈춤";
            else if (state == AP_ENABLED && held > noHostapdMs && !hostapdCached(time)) repairReason = "hostapd 없음";
            else if (state == AP_ENABLED && held > noProjectionModeMs && mode == 0) repairReason = "프로젝션 모드 아님(0)";
            else if (state == AP_ENABLED && held > idleNormalModeMs && mode == 1 && clientCount() == 0 && !projectionActive()) repairReason = "일반 모드(1), 연결 기기 없음";
            else if (state == AP_FAILED && held > failedMs) repairReason = "실패 상태";
            else if (state == AP_DISABLED && justWoke) { if (turnOn("깨어난 뒤 꺼져 있음", true)) wakeAt = -1; }
            else if (state == AP_DISABLING && held > enablingStuckMs) repairReason = "끄는 중에 멈춤";
            else if (state == AP_DISABLED && held > disabledMs) { repairReason = "꺼진 상태 " + (held / 1000) + "초"; repairByTurnOn = true; }
            if (repairReason != null) {
                if (settingOn("auto-repair")) { repairSkipped = null; if (repairByTurnOn) turnOn(repairReason); else restart(repairReason); }
                else {
                    String kind = repairByTurnOn ? "꺼진 채 있음" : repairReason;
                    if (!kind.equals(repairSkipped)) {
                        repairSkipped = kind;
                        log("핫스팟 자동 복구가 꺼져 있어 그대로 둠: " + repairReason);
                        putInfo("state-hotspot", kind + " — 자동 복구가 꺼져 있어 그대로 둠");
                    }
                }
            } else if (state == AP_ENABLED) repairSkipped = null;
            // 핫스팟이 정말 준비됐는지(켜짐·프로젝션 모드·wlan0 주소) 한 번 기록 — 휴대폰 연결 시도와 시각을 비교하는 용도
            if (state == AP_ENABLED && mode == 2 && readySeenFor != stateSince
                    && (addressCheckedAt < 0 || time - addressCheckedAt >= 500) && (addressCheckedAt = time) > 0 && wlanHasAddress()) {
                readySeenFor = stateSince;
                log("핫스팟 준비 완료(켜짐·모드 2·wlan0 주소) — 이 시점 뒤에 휴대폰이 블루투스로 붙어야 AA 가 자동 연결됨");
                putInfo("state-hotspot", "켜짐 · 무선 프로젝션 준비 완료");
            }
            // AA 깨우기: 준비 완료 상태면 시동 한 번에 1회(순정이 못 붙이면 대신 부탁). 진행 중·이미 함이면 아무것도 안 함
            // 동글이 다시 잡혀 핫스팟이 돌아온 뒤에는 AA 가 안 붙어 있으면 한 번 더
            if (state == AP_ENABLED && readySeenFor == stateSince) {
                if (dongleReturnedAt >= 0) startAaRewake();
                else startAaWake("핫스팟 준비 완료");
            }
        }
    }
    static boolean wlanHasAddress() {
        return exec("ip", "-4", "addr", "show", "dev", "wlan0").indexOf("inet ") >= 0;
    }
    // hostapd 는 /proc 전체를 훑어야 하므로 5초에 한 번만 본다
    boolean hostapdCached(long time) {
        if (hostapdCheckedAt < 0 || time - hostapdCheckedAt >= 5000) { hostapdSeen = hostapdRunning(); hostapdCheckedAt = time; }
        return hostapdSeen;
    }
    boolean isGated() {
        String sum = md5(HAL_LIB);
        for (String gated : GATED_MD5) if (gated.equals(sum)) return true;
        return false;
    }

    // ---------------------------------------------------------------- AA 깨우기 (순정 프로젝션 서비스에 AA 연결 부탁)
    static final String PP_SERVICE = "phoneprojection", PP_INTERFACE = "android.phoneprojection.IPPManager";
    static final String MODE_SERVICE = "com.hkmc.micom.mode", MODE_INTERFACE = "com.hkmc.mode.IModeManager";
    static final String PP_PROCESS = "com.daudio.app.phoneprojection", GPM_PROCESS = "com.google.android.projection";
    static final String PP_DATABASE = "/data/data/com.daudio.app.phoneprojection/databases/WirelessPhoneProjection.db";
    // ---------------------------------------------------------------- NEMESIS 패키지 설정(1.18.0~)
    // Manager 의 패키지 페이지에 보이는 설정. 값은 NEMESIS 가 아래 파일에 "키=값" 줄로 쓰고(이름 바꾸기로 통째 교체) 누구나 읽을 수 있다.
    // 1.18 미만이면 파일이 없어 모두 기본값(켬)으로 동작한다. 데몬은 2초마다 다시 읽어 바뀐 값을 바로 쓴다.
    static final String PACKAGE_ID = "Danpung-Only-WiFidriver";
    static final String SETTINGS_FILE = "/data/nemesis/settings/" + PACKAGE_ID;
    static final String[][] BEHAVIOR_SETTINGS = {                     // 켜기/끄기 설정: 키, 로그에 쓰는 이름, 기본값
        { "aa-wake", "안드로이드 오토 자동 연결 보조", "1" }, { "auto-repair", "핫스팟 자동 복구", "1" },
        { "link-log", "안드로이드 오토 끊김 원인 기록", "1" }, { "keep-hotspot", "시동을 꺼도 핫스팟 유지", "0" },
        { "fast-first", "빠른 첫 연결 시도(실험)", "1" } };
    static long settingsEveryMs = 2000;
    static final Object settingsLock = new Object();
    static Map<String, String> settingValues = new HashMap<String, String>();
    static long settingsReadAt = -1;
    static boolean settingsPresent() { return new File(root + SETTINGS_FILE).isFile(); }
    // 값 파일을 다시 읽는다(정해진 간격마다만). 켜기/끄기 설정이 바뀌었으면 로그에 남긴다
    static void refreshSettings() {
        Map<String, String> before, after = new HashMap<String, String>();
        synchronized (settingsLock) {
            long time = now();
            if (settingsReadAt >= 0 && time - settingsReadAt < settingsEveryMs) return;
            settingsReadAt = time;
            try {
                BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(root + SETTINGS_FILE), "UTF-8"), 2048);
                try {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.startsWith("#")) continue;
                        int equals = line.indexOf('=');
                        if (equals > 0 && !after.containsKey(line.substring(0, equals))) after.put(line.substring(0, equals), line.substring(equals + 1));
                    }
                } finally { reader.close(); }
            } catch (Exception noFile) { after.clear(); }       // 파일 없음(1.18 미만·설정 없음): 기본값
            before = settingValues; settingValues = after;
        }
        if (!infoEnabled || (before.isEmpty() && after.isEmpty())) return;   // 기록은 데몬만(상태 조회 출력에 섞이지 않게)
        for (String[] behavior : BEHAVIOR_SETTINGS) {
            String wasValue = before.containsKey(behavior[0]) ? before.get(behavior[0]) : behavior[2];
            String isValue = after.containsKey(behavior[0]) ? after.get(behavior[0]) : behavior[2];
            boolean isOn = "1".equals(isValue);
            if (before.containsKey(behavior[0]) && !wasValue.equals(isValue)) log("설정 바뀜: " + behavior[1] + " " + (isOn ? "켬" : "끔"));
            else if (!before.containsKey(behavior[0]) && after.containsKey(behavior[0]) && !isValue.equals(behavior[2])) log("설정: " + behavior[1] + " " + (isOn ? "켬" : "끔"));
        }
    }
    // 켜기/끄기 설정(기본 켬). 값 파일이 없거나 키가 없으면 켬
    static boolean settingOn(String key) { return !"0".equals(settingValue(key, "1")); }
    // 설정 값. 값 파일이 없거나 키가 없으면 fallback
    static String settingValue(String key, String fallback) {
        refreshSettings();
        synchronized (settingsLock) { String value = settingValues.get(key); return value != null ? value : fallback; }
    }

    // 상태 정보 줄(info): 바뀐 것만, 한 스레드가 차례로 쓴다(같은 키를 여러 번 바꾸면 마지막 값만). 쓸 때마다 저장소에 기록되므로
    // 바뀔 때만 부른다. 값 파일이 없으면(1.18 미만) 쓰지 않는다. 데몬 모드에서만 쓴다(상태 조회 등 다른 모드는 쓰지 않음)
    static boolean infoEnabled;
    static final Map<String, String> infoWanted = new java.util.LinkedHashMap<String, String>();
    static final Map<String, String> infoSent = new HashMap<String, String>();
    static Thread infoWriter;
    static void putInfo(String key, String text) {
        if (!infoEnabled) return;
        if (text.length() > 250) text = text.substring(0, 250);
        synchronized (infoWanted) {
            if (text.equals(infoSent.get(key)) && !infoWanted.containsKey(key)) return;
            infoWanted.put(key, text);
            infoWanted.notifyAll();
            if (infoWriter != null) return;
            infoWriter = new Thread("setting-info") { public void run() {
                while (true) {
                    Map<String, String> batch;
                    synchronized (infoWanted) {
                        while (infoWanted.isEmpty()) { try { infoWanted.wait(); } catch (InterruptedException stop) { return; } }
                        batch = new java.util.LinkedHashMap<String, String>(infoWanted); infoWanted.clear();
                    }
                    if (!settingsPresent()) continue;
                    for (Map.Entry<String, String> entry : batch.entrySet()) {
                        synchronized (infoWanted) { if (entry.getValue().equals(infoSent.get(entry.getKey()))) continue; }
                        exec("nemesis", "setting", "set", "--quiet", PACKAGE_ID, entry.getKey(), entry.getValue());
                        synchronized (infoWanted) { infoSent.put(entry.getKey(), entry.getValue()); }
                    }
                }
            } };
            infoWriter.setDaemon(true); infoWriter.start();
        }
    }

    static final String AA_WAKE_DIR = "/data/local/tmp/Danpung-Only-WiFidriver";
    static final String AA_WAKE_OFF = AA_WAKE_DIR + "/aa-wake.off";              // 설정이 없는 NEMESIS(1.18 미만)에서 이 파일이 있으면 AA 깨우기를 하지 않음
    // AA 깨우기를 하지 않는가: 설정 값 파일이 있으면 "안드로이드 오토 자동 연결 보조" 설정을, 없으면 예전 끄기 파일을 본다
    static boolean aaWakeOff() { return settingsPresent() ? !settingOn("aa-wake") : new File(root + AA_WAKE_OFF).exists(); }
    static String aaWakeOffWhere() { return settingsPresent() ? "패키지 설정" : AA_WAKE_OFF; }
    static final int PP_TYPE_AA = 2;
    static final String[] BT_DEVICE_GETTERS = { "getBtHfpConnectDevice", "getBtA2dp1ConnectDevice", "getBtA2dp2ConnectDevice", "getConnectedDeviceBtAddress" };

    // 순정 시스템 서비스의 AIDL 인터페이스 객체. 메서드는 공개 인터페이스 쪽에서 찾는다(Proxy 클래스는 비공개)
    static final class SystemInterface {
        final Object target; final Class<?> type;
        SystemInterface(Object target, Class<?> type) { this.target = target; this.type = type; }
        static SystemInterface get(String serviceName, String interfaceName) {
            try {
                Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, serviceName);
                if (binder == null) return null;
                Class<?> type = Class.forName(interfaceName);
                Object target = Class.forName(interfaceName + "$Stub").getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder);
                return target == null ? null : new SystemInterface(target, type);
            } catch (Throwable unavailable) { return null; }
        }
        Object call(String name, Class<?>[] types, Object... values) throws Exception {
            return type.getMethod(name, types).invoke(target, values);
        }
        String text(String name) {                                    // 인자 없는 문자열 메서드, 실패하면 ""
            try { Object value = call(name, new Class<?>[0]); return value == null ? "" : value.toString().trim(); }
            catch (Throwable unavailable) { return ""; }
        }
        int flag(String name) {                                       // 인자 없는 boolean 메서드: 1 참, 0 거짓, -1 모름
            try { Object value = call(name, new Class<?>[0]); return Boolean.TRUE.equals(value) ? 1 : (Boolean.FALSE.equals(value) ? 0 : -1); }
            catch (Throwable unavailable) { return -1; }
        }
    }

    // 블루투스 주소를 "AA:BB:CC:DD:EE:FF" 로. 주소가 아니거나 00:00:.. 이면 ""
    static String normalizeBtAddress(String raw) {
        if (raw == null) return "";
        String hex = raw.trim().toUpperCase().replace(":", "").replace("-", "");
        if (hex.length() != 12) return "";
        for (int index = 0; index < 12; index++) if (Character.digit(hex.charAt(index), 16) < 0) return "";
        if (hex.equals("000000000000")) return "";
        StringBuilder address = new StringBuilder();
        for (int index = 0; index < 12; index += 2) { if (index > 0) address.append(':'); address.append(hex, index, index + 2); }
        return address.toString();
    }
    // 로그에는 주소 끝 두 자리만
    static String maskBtAddress(String address) { return address.length() >= 5 ? "..:" + address.substring(address.length() - 5) : "?"; }

    // 자동 연결이 켜진 AA 폰 기록(순정 무선 프로젝션 DB). 최근 등록(_idnum 큰 것) 순. 읽지 못하면 null
    static List<String> loadAutoConnectAaPhones() {
        File copyDirectory = new File(root + AA_WAKE_DIR + "/ppdb");
        try {
            File source = new File(root + PP_DATABASE);
            if (!source.isFile()) return null;
            copyDirectory.mkdirs();
            File copy = new File(copyDirectory, "pp.db");
            for (String suffix : new String[] { "", "-wal", "-journal", "-shm" }) new File(copy.getPath() + suffix).delete();
            for (String suffix : new String[] { "", "-wal", "-journal" }) {      // 쓰는 중인 원본은 건드리지 않고 복사본을 연다
                File part = new File(source.getPath() + suffix);
                if (part.isFile()) copyFile(part, new File(copy.getPath() + suffix));
            }
            Class<?> database = Class.forName("android.database.sqlite.SQLiteDatabase");
            Class<?> cursorType = Class.forName("android.database.Cursor");
            Object handle = database.getMethod("openDatabase", String.class, Class.forName("android.database.sqlite.SQLiteDatabase$CursorFactory"), int.class)
                    .invoke(null, copy.getPath(), null, 0);                // 0 = OPEN_READWRITE (복사본이라 안전, WAL 반영용)
            List<String> phones = new ArrayList<String>();
            int rowCount = 0, aaCount = 0;
            try {
                // 정수 칼럼(0/1)은 getInt != 0 으로 본다. 마지막 연결 폰(last_connection)을 먼저, 그다음 최근 등록 순
                Object cursor = database.getMethod("rawQuery", String.class, String[].class).invoke(handle,
                        "SELECT bt_address, pp_type, on_off, auto_connection FROM device_list ORDER BY last_connection DESC, _idnum DESC", null);
                try {
                    Method moveToNext = cursorType.getMethod("moveToNext"), getString = cursorType.getMethod("getString", int.class),
                           getInt = cursorType.getMethod("getInt", int.class);
                    while (Boolean.TRUE.equals(moveToNext.invoke(cursor))) {
                        rowCount++;
                        String address = normalizeBtAddress((String) getString.invoke(cursor, 0));
                        boolean aaPhone = (Integer) getInt.invoke(cursor, 1) == PP_TYPE_AA;
                        if (aaPhone) aaCount++;
                        boolean switchedOn = (Integer) getInt.invoke(cursor, 2) != 0;
                        boolean autoConnect = (Integer) getInt.invoke(cursor, 3) != 0;
                        if (address.length() > 0 && aaPhone && switchedOn && autoConnect && !phones.contains(address)) phones.add(address);
                    }
                } finally { cursorType.getMethod("close").invoke(cursor); }
            } finally { database.getMethod("close").invoke(handle); }
            log("AA 깨우기: 순정 폰 기록 " + rowCount + "개 중 AA " + aaCount + "개, 그중 자동 연결 켜짐 " + phones.size() + "개");
            return phones;
        } catch (Throwable unreadable) {
            return null;
        } finally {
            File[] leftovers = copyDirectory.listFiles();                  // 폰 기록 복사본은 남기지 않는다
            if (leftovers != null) for (File leftover : leftovers) leftover.delete();
        }
    }
    static void copyFile(File source, File target) throws Exception {
        InputStream input = new FileInputStream(source);
        try {
            FileOutputStream output = new FileOutputStream(target);
            try { byte[] buffer = new byte[16384]; int count; while ((count = input.read(buffer)) > 0) output.write(buffer, 0, count); }
            finally { output.close(); }
        } finally { input.close(); }
    }

    // /proc/<pid>/cmdline 이 이름으로 시작하는 프로세스가 있는가
    static boolean processRunning(String namePrefix) {
        File[] processes = new File(root + "/proc").listFiles();
        if (processes == null) return false;
        for (File process : processes) {
            String name = process.getName();
            if (name.length() == 0 || !Character.isDigit(name.charAt(0))) continue;
            String commandLine = readFirstLine("/proc/" + name + "/cmdline");
            int end = commandLine.indexOf('\0');
            if (end >= 0) commandLine = commandLine.substring(0, end);
            if (commandLine.startsWith(namePrefix)) return true;
        }
        return false;
    }

    // AA 기록: 순정 AA 연결 단계와 무선 연결 끊김 원인이 찍히는 logcat 줄만 골라 핫스팟 로그에 옮긴다.
    // 폰 주소는 끝 두 자리만, 블루투스 기기 이름은 "폰" 으로 가린다. 시동이 켜져 있는 동안 계속 돈다(끊김 원인 기록)
    static final String[] AA_LOG_TAGS = { "AAProjection:V", "PhoneProjection:V", "BTCMStateMachine:V", "BTCMService:V",
                                          "GalReceiver:V", "GalReceiverService:V", "hostapd:V", "WifiMonitor:V" };
    // 연결 단계(시동 직후 AA 가 붙을 때까지 모두 기록)
    static final String[] AA_LOG_KEYS = {
        "Bluetooth Connection is successed", "Bluetooth Connection is failed", "Bluetooth is disconnected", "START_SPP_CONNECT_FOR_CONNECTIVITY",
        "onBTCMSppStatusChanged", "btcmSetupConnectivityConnectionStatus", "onBTCMBusyStatusChanged", "connectivitySppConnect",
        "Sent WifiVersionRequest", "wirelessSupported = ", "getWiFiApMode", "return APMode.UNKNOWN", "isWifiApEnable = ",
        "requestWLDeviceReadyStatusUpdate", "PP Service is Running", "is not Ready Device", "isCheckReady ret = false",
        "Sent start request", "MSG_WIFI_TRANSPORT_INIT retu", "Connection status STATUS_", "onConnectedCallback", "retry Wireless connection",
        "ACTION_WIRELESS_SPP_CONNECT_TIMEOUT", "==> rfcommDisconnect", "onSppConnect", "Already AA", "connectivityConnectionTimeout",
        "canStartConnection = false", "getWirelessConnection = false", "connectPP",
        "AP-STA-", "excessive missing acks", "inactivity", "AP-DISABLED", "AP-ENABLED" };
    // 주행 중(AA 가 붙은 뒤): 끊김 원인만
    static final String[] LINK_LOG_KEYS = {
        "AP-STA-", "excessive missing acks", "inactivity", "AP-DISABLED", "AP-ENABLED", "link down",
        "Connection status STATUS_", "Sent start request", "onConnectedCallback", "ByeBye", "isconnect",
        "timed out", "timeout", "Timeout", "reset by peer", "broken pipe", "keepalive", "keep-alive",
        "Bluetooth Connection is successed", "Bluetooth Connection is failed", "onBTCMSppStatusChanged",
        "requestWLDeviceReadyStatusUpdate", "is not Ready Device", "PP Service is Running", "USB connected!", "DELAYMODE" };
    // 주행 중 기록에서 늘 적는 끊김 원인·다시 붙는 줄(보통 줄 한도와 따로 센다)
    static final String[] LINK_LOG_PRIORITY = {
        "ping timed out", "Session Disconnected", "USB connected!", "onDisconnected retry", "rfcommDisconnect",
        "AP-STA-DISCONNECTED", "AP-STA-CONNECTED", "AP-DISABLED", "AP-ENABLED", "excessive missing acks", "ByeBye",
        "Bluetooth is disconnected", "DELAYMODE", "Sent start request", "Connection status STATUS_", "reset by peer", "broken pipe" };
    // 주행 중 기록에서 빼는 줄: 블루투스 상태기계의 단계 줄, 5분·10분마다 찍히는 핫스팟 타이머·키 갱신 성공 줄
    static final String[] LINK_LOG_NOISE = {
        "processMessage", "BTCMSMStackEventHandler", "Enter BTCM", "Exit BTCM", "onBTCMDeviceConnectionInformationsChanged",
        "setDisconnectReason", "btcmOnlyA2dpDisconnect", "btcmA2dpDisconnect", "btcmAvrcpDisconnect", "start disconnection to",
        "statusbar clear", "timeout_next=0", "register ap_handle_timer", "reschedule ap_handle_timer", "(retry counter 1)",
        "mInitPopup", "APMode.UNKNOWN", "not exist DeviceStatusInfo", "Do not sequence Disconnect", "Already Disconnecting" };
    static final String BTCM_MAIN_PREFIX = "BTCMStateMachine: <> ", BTCM_COPY_PREFIX = "BTCMStateMachine: <BTCM> ";
    static String btcmCanonical(String body) { return body.startsWith(BTCM_COPY_PREFIX) ? BTCM_MAIN_PREFIX + body.substring(BTCM_COPY_PREFIX.length()) : body; }
    static boolean containsAny(String line, String[] keys) {
        for (String key : keys) if (line.indexOf(key) >= 0) return true;
        return false;
    }
    static final java.util.regex.Pattern MAC_PATTERN = java.util.regex.Pattern.compile("([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}");
    // 순정 로그는 주소 뒤쪽을 "6C:AC:C2:**:**:**" 처럼 가려서 찍는다 → 앞 세 바이트(제조사)만 쓸 수 있다
    static final java.util.regex.Pattern BT_PREFIX = java.util.regex.Pattern.compile("([0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}):([0-9A-Fa-f]{2}|\\*\\*)");
    static final java.util.regex.Pattern BT_NAME_PAREN = java.util.regex.Pattern.compile("(successed to \\(|failed to \\(|disconnected \\()[^,()]{1,60},");
    static final java.util.regex.Pattern BT_NAME_DEVICE = java.util.regex.Pattern.compile("device: .{1,60}? status:");
    static final java.util.regex.Pattern BT_NAME_BRACKET = java.util.regex.Pattern.compile("requestWLDeviceReadyStatusUpdate \\[[^\\]]{1,60}\\]");
    static long aaLogMaxMs = 300000, aaLogKeepMs = 180000, linkBudgetWindowMs = 1800000;
    static int aaLogMaxLines = 400, linkBudgetLines = 150, linkPriorityLines = 160;   // 끊김 한 번에 원인 줄 11줄쯤 → 30분에 14번쯤까지

    static final class AaLogWatcher extends Thread {
        volatile String btConnectedPrefix = "";             // logcat 으로 본 마지막 블루투스 연결 폰의 주소 앞 세 바이트(끊기면 "")
        volatile long btConnectedAt = -1;                   // 그 줄을 읽은 때(데몬 시계)
        // 읽은 순서 번호(시작할 때 버퍼의 지난 줄부터 시간 순으로 읽음)로 사건의 앞뒤를 본다
        volatile long seq, btConnectedSeq, readySentSeq, ppRunningSeq, startRequestSeq, notReadySeq, stockConnectSeq, successSeq;
        volatile long ppRunningAt = -1, readySentAt = -1;  // 그 줄을 읽은 때
        volatile long sessionDropAt = -1;                   // 순정이 무선 AA 세션이 끊겼다고 적은 때(10초 안에 이어진 줄은 한 번으로)
        private long sessionLineAt = -1;                    // 마지막 끊김 줄을 읽은 때(묶음은 마지막 줄 기준으로 이어 감)
        volatile long eventSeq;                             // AA 깨우기에 쓰는 사건(준비·시작·연결 결과·블루투스)이 생길 때만 오르는 번호
        final Object eventLock = new Object();
        final long startedWall = System.currentTimeMillis(), startedMono = now();   // 기록기 시작(벽시계·데몬 시계)
        // 사건 번호가 seenSeq 에서 바뀌었거나 timeoutMs 가 지나면 돌아온다(AA 깨우기가 신호에 바로 반응하게)
        void awaitChange(long seenSeq, long timeoutMs) {
            if (timeoutMs <= 0) return;
            synchronized (eventLock) {
                if (eventSeq != seenSeq) return;
                try { eventLock.wait(timeoutMs); } catch (InterruptedException ignored) { }
            }
        }
        volatile long stopAt;
        volatile boolean running = true;
        volatile boolean linkOnly;                          // true: 연결 단계가 끝나 끊김 원인 줄만 기록
        private Process process;
        AaLogWatcher() { super("aa-log"); setDaemon(true); stopAt = now() + aaLogMaxMs; }
        void stopSoon(long delayMs) { stopAt = Math.min(stopAt, now() + delayMs); }
        void keepAlive(long delayMs) { stopAt = Math.max(stopAt, now() + delayMs); }
        public void run() {
            int phaseWritten = 0, budgetWritten = 0, priorityWritten = 0, repeats = 0;
            long budgetStart = now();
            String lastBody = "", lastMessage = "";
            boolean budgetNoticed = false, priorityNoticed = false, phaseNoticed = false;
            boolean replayEnded = false;                    // 시작 때 버퍼에서 다시 읽는 지난 줄이 끝났나
            boolean wasLinkOnly = linkOnly;
            boolean lastWritten = false;                    // 바로 앞의 다른 줄을 실제로 적었는가(안 적은 줄의 반복은 세지 않음)
            try {
                List<String> command = new ArrayList<String>();
                command.add("logcat"); command.add("-v"); command.add("time");
                for (String tag : AA_LOG_TAGS) command.add(tag);
                command.add("*:S");
                process = new ProcessBuilder(command).redirectErrorStream(true).start();
                process.getOutputStream().close();
                final Process watched = process;
                Thread killer = new Thread("aa-log-stop") { public void run() {     // 줄이 안 와도 정해진 때 끝낸다
                    while (running && now() < stopAt) ApDaemon.sleep(1000);
                    watched.destroy();
                } };
                killer.setDaemon(true); killer.start();
                BufferedReader lines = new BufferedReader(new InputStreamReader(process.getInputStream()), 4096);
                String line;
                while ((line = lines.readLine()) != null && now() < stopAt) {
                    boolean onlyLink = linkOnly;                // 이 줄을 처리하는 동안 같은 값으로
                    if (wasLinkOnly && !onlyLink) { phaseWritten = 0; phaseNoticed = false; }   // 다시 붙는 과정 기록을 새로 시작
                    wasLinkOnly = onlyLink;
                    boolean phaseKey = false, linkKey = false;
                    for (String candidate : AA_LOG_KEYS) if (line.indexOf(candidate) >= 0) { phaseKey = true; break; }
                    for (String candidate : LINK_LOG_KEYS) if (line.indexOf(candidate) >= 0) { linkKey = true; break; }
                    if (!phaseKey && !linkKey) continue;
                    seq++;
                    boolean replay = false;                     // 앞 기록기가 이미 봤거나, 기록기가 없던 동안 찍힌 버퍼의 지난 줄
                    if (!replayEnded) {
                        long written = logLineWallTime(line);
                        if (now() - startedMono >= replayWindowMs || (written >= 0 && written >= startedWall - replayMarginMs)) replayEnded = true;
                        else replay = written >= 0;
                    }
                    if (noteEvent(line, replay)) synchronized (eventLock) { eventSeq++; eventLock.notifyAll(); }
                    boolean causeLine = linkKey && containsAny(line, LINK_LOG_PRIORITY);   // 끊김 원인·다시 붙는 줄은 연결 단계에도 적는다
                    if (onlyLink && replay) continue;           // 끊김 원인 단계에서 다시 켠 기록기: 지난 줄은 다시 적지 않음
                    if (onlyLink ? !linkKey : !(phaseKey || causeLine)) continue;
                    boolean priority = onlyLink && causeLine;
                    if (onlyLink && !priority && containsAny(line, LINK_LOG_NOISE)) continue;
                    String message = cleanLogLine(line);
                    if (message.equals(lastMessage)) continue;                             // 같은 시각에 두 번 찍힌 줄
                    int space = message.indexOf(' ');
                    String body = space > 0 ? message.substring(space + 1) : message;   // 시각을 뺀 본문으로 반복을 가린다
                    // 순정은 같은 내용을 "<>" 줄과 "<BTCM>" 줄로 두 번 찍는다(순서는 어느 쪽이 먼저일 수도 있음) → 바로 앞 줄의 사본이면 뺀다
                    if (!body.equals(lastBody) && body.startsWith("BTCMStateMachine: <") && btcmCanonical(body).equals(btcmCanonical(lastBody))) continue;
                    lastMessage = message;
                    if (body.equals(lastBody)) { if (lastWritten) repeats++; continue; }
                    if (repeats > 0) { log("[AA 기록] (앞 줄 " + repeats + "번 더)"); repeats = 0; }
                    lastBody = body;
                    lastWritten = false;
                    if (!onlyLink) {
                        if (phaseWritten >= aaLogMaxLines) {
                            if (!phaseNoticed) { log("[AA 기록] (연결 과정 줄이 " + aaLogMaxLines + "줄이 되어 더 적지 않음)"); phaseNoticed = true; }
                            continue;
                        }
                        phaseWritten++;
                    } else {
                        if (now() - budgetStart >= linkBudgetWindowMs) {
                            budgetStart = now(); budgetWritten = 0; priorityWritten = 0; budgetNoticed = false; priorityNoticed = false;
                        }
                        long windowMinutes = linkBudgetWindowMs / 60000;
                        if (priority) {
                            if (priorityWritten >= linkPriorityLines) {
                                if (!priorityNoticed) { log("[AA 기록] (끊김 원인 줄도 많아 " + windowMinutes + "분 동안 더 적지 않음)"); priorityNoticed = true; }
                                continue;
                            }
                            priorityWritten++;
                        } else {
                            if (budgetWritten >= linkBudgetLines) {
                                if (!budgetNoticed) { log("[AA 기록] (줄이 많아 " + windowMinutes + "분 동안은 끊김 원인 줄만 적음)"); budgetNoticed = true; }
                                continue;
                            }
                            budgetWritten++;
                        }
                    }
                    lastWritten = true;
                    log("[AA 기록] " + message);
                }
            } catch (Throwable unavailable) {
                log("AA 기록: logcat 을 읽지 못함 — " + rootCause(unavailable));
            } finally {
                if (repeats > 0) log("[AA 기록] (앞 줄 " + repeats + "번 더)");
                running = false;
                if (process != null) process.destroy();
            }
        }
        // AA 깨우기·끊김 확인에 쓰는 사건이면 true. replay: 기록기를 다시 켤 때 버퍼에서 다시 읽은 지난 줄
        private boolean noteEvent(String line, boolean replay) {
            if (line.indexOf("Bluetooth Connection is successed to") >= 0) {
                java.util.regex.Matcher prefix = BT_PREFIX.matcher(line.substring(line.indexOf("successed to")));
                btConnectedPrefix = prefix.find() ? prefix.group(1).toUpperCase() : "?";
                btConnectedAt = now(); btConnectedSeq = seq;
            } else if (line.indexOf("Bluetooth is disconnected") >= 0 && line.indexOf("AUDIO_ONLY") < 0) {
                btConnectedPrefix = "";                     // 음악(A2DP)만 끊긴 것은 폰이 떠난 게 아님(AA 가 소리를 가져감)
            } else if (line.indexOf("send requestWLDeviceReadyStatusUpdate") >= 0 && (line.trim().endsWith(" 1") || line.trim().endsWith("(1)"))) {
                readySentAt = now(); readySentSeq = seq;     // AA 앱(GPM)이 폰 프로젝션에 "준비 1" 보냄(시각을 먼저: 번호를 본 쪽이 새 시각을 읽게)
            } else if (line.indexOf("PP Service is Running") >= 0) {
                ppRunningAt = now(); ppRunningSeq = seq;
            } else if (line.indexOf("Sent start request") >= 0) {
                startRequestSeq = seq;                      // 폰에 Wi-Fi 연결 요청을 보냄
            } else if (line.indexOf("is not Ready Device") >= 0) {
                notReadySeq = seq;
            } else if (line.indexOf("[PP -> AA] connectPP") >= 0) {
                stockConnectSeq = seq;                      // 폰 프로젝션이 스스로 연결을 시작함
            } else if (line.indexOf("Connection status STATUS_SUCCESS") >= 0) {
                successSeq = seq;
            } else if (line.indexOf("AA ping timed out") >= 0 || line.indexOf("Current Activated Session Disconnected") >= 0) {
                if (replay) return false;                   // 이미 처리했거나 기록기가 없던 동안의 끊김 — 지금 끊긴 게 아님
                long time = now();                          // 짧은 끊김 확인용(3초 안에 다시 붙으면 연결 감시에는 안 보일 수 있음)
                if (sessionLineAt < 0 || time - sessionLineAt > sessionDropMergeMs) sessionDropAt = time;   // 10초 안에 이어지는 줄은 한 묶음
                sessionLineAt = time;
            } else return false;
            return true;
        }
    }
    // logcat "-v time" 줄 앞의 "12-24 15:21:16.526" → 벽시계 ms(형식이 다르면 -1)
    static long logLineWallTime(String line) {
        if (line.length() < 18 || line.charAt(2) != '-' || line.charAt(5) != ' ' || line.charAt(8) != ':' || line.charAt(11) != ':' || line.charAt(14) != '.') return -1;
        try {
            int month = Integer.parseInt(line.substring(0, 2)), day = Integer.parseInt(line.substring(3, 5));
            int hour = Integer.parseInt(line.substring(6, 8)), minute = Integer.parseInt(line.substring(9, 11));
            int second = Integer.parseInt(line.substring(12, 14)), milli = Integer.parseInt(line.substring(15, 18));
            java.util.Calendar calendar = java.util.Calendar.getInstance();
            long wallNow = calendar.getTimeInMillis();
            calendar.set(calendar.get(java.util.Calendar.YEAR), month - 1, day, hour, minute, second);
            calendar.set(java.util.Calendar.MILLISECOND, milli);
            if (calendar.getTimeInMillis() > wallNow + 86400000L) calendar.add(java.util.Calendar.YEAR, -1);   // 해가 바뀐 경우
            return calendar.getTimeInMillis();
        } catch (NumberFormatException unreadable) { return -1; }
    }
    // "12-24 15:21:16.526 I/PhoneProjection( 1234): 글" → "15:21:16.526 PhoneProjection: 글"
    // 폰 주소는 끝 두 자리만, 블루투스 기기 이름은 "폰", 220자까지
    static String cleanLogLine(String line) {
        String text = line;
        int level = text.indexOf('/');
        if (text.length() > 20 && level > 18) {
            String time = text.substring(6, 18).trim();
            String rest = text.substring(level + 1);
            int pidOpen = rest.indexOf('(');
            int colon = rest.indexOf("):");
            if (pidOpen > 0 && colon > pidOpen) rest = rest.substring(0, pidOpen).trim() + ":" + rest.substring(colon + 2);
            text = time + " " + rest;
        }
        java.util.regex.Matcher mac = MAC_PATTERN.matcher(text);
        StringBuffer masked = new StringBuffer();
        while (mac.find()) { String found = mac.group(); mac.appendReplacement(masked, "..:" + found.substring(found.length() - 5).toUpperCase()); }
        mac.appendTail(masked);
        String result = masked.toString();
        result = BT_NAME_PAREN.matcher(result).replaceAll("$1폰,");
        result = BT_NAME_DEVICE.matcher(result).replaceAll("device: 폰 status:");
        result = BT_NAME_BRACKET.matcher(result).replaceAll("requestWLDeviceReadyStatusUpdate [폰]");
        result = result.trim();
        return result.length() > 220 ? result.substring(0, 220) + "…" : result;
    }
    // 지금 블루투스로 붙어 있는 기기 주소들
    static List<String> connectedBtDevices(SystemInterface projection, AaLogWatcher watcher) {
        List<String> devices = new ArrayList<String>();
        for (String getter : BT_DEVICE_GETTERS) {
            String address = normalizeBtAddress(projection.text(getter));
            if (address.length() > 0 && !devices.contains(address)) devices.add(address);
        }
        return devices;
    }
    // 연결할 폰: AA 기록(자동 연결 켜짐) 중 블루투스에 붙은 것(순정 조회 → logcat 의 주소 앞 세 바이트), 없으면 기록의 첫 폰(마지막 연결 폰).
    // 블루투스 확인은 필수가 아니다 — 폰이 아직 준비되지 않았으면 AA 앱(GPM)이 연결 요청을 그냥 무시한다.
    // 기록을 못 읽었으면(null) 순정 조회의 첫 기기(통화 프로필 우선), 그것도 없으면 null
    static String pickAaPhone(List<String> aaPhones, List<String> btDevices, String btPrefix) {
        if (aaPhones == null) return btDevices.isEmpty() ? null : btDevices.get(0);
        for (String phone : aaPhones) if (btDevices.contains(phone)) return phone;
        if (btPrefix != null && btPrefix.length() == 8) for (String phone : aaPhones) if (phone.startsWith(btPrefix)) return phone;
        return aaPhones.isEmpty() ? null : aaPhones.get(0);
    }
    static boolean phoneOnBluetooth(String phone, List<String> btDevices, AaLogWatcher watcher) {
        return phone != null && (btDevices.contains(phone) || (watcher != null && watcher.btConnectedPrefix.length() == 8 && phone.startsWith(watcher.btConnectedPrefix)));
    }
    // 진단 한 줄: 순정 조회값(블루투스 4종·무선 연결 상태·폰 준비 상태)과 logcat 으로 본 블루투스 폰
    static String aaDiagnostics(SystemInterface projection, AaLogWatcher watcher, String phone) {
        StringBuilder text = new StringBuilder("순정 조회");
        String[] labels = { "hfp", "a2dp1", "a2dp2", "con" };
        for (int index = 0; index < BT_DEVICE_GETTERS.length; index++) {
            String raw = projection.text(BT_DEVICE_GETTERS[index]);
            String address = normalizeBtAddress(raw);
            text.append(' ').append(labels[index]).append('=').append(address.length() > 0 ? maskBtAddress(address) : (raw.length() == 0 ? "-" : "?"));
        }
        text.append(" / logcat 블루투스=").append(watcher != null && watcher.btConnectedPrefix.length() > 0 ? (watcher.btConnectedPrefix.length() == 8 ? "붙음" : "붙음(주소 모름)") : "-");
        try { Object state = projection.call("getWirelessConnectState", new Class<?>[0]); text.append(" / 무선연결상태=").append(state); } catch (Throwable unknown) { text.append(" / 무선연결상태=?"); }
        if (phone != null) {
            try { Object ready = projection.call("isWLDeviceReadyState", new Class<?>[] { String.class, String.class }, phone, null); text.append(" / 폰 준비=").append(ready); }
            catch (Throwable unknown) { text.append(" / 폰 준비=?"); }
        }
        text.append(" / AA 세션=").append(maskOrDash(normalizeBtAddress(projection.text("getAAConnectedBTAddress"))));
        return text.toString();
    }
    static String maskOrDash(String address) { return address.length() > 0 ? maskBtAddress(address) : "-"; }
    static boolean aaSessionActive(SystemInterface projection) {
        return normalizeBtAddress(projection.text("getAAConnectedBTAddress")).length() > 0 || projectionActive();
    }
    // 통화·후진 중이면 이유, 아니면 null
    static String aaBusyReason(SystemInterface projection, SystemInterface mode) {
        if (projection.flag("isBtCalling") == 1 || projection.flag("isBtIncomingCall") == 1) return "통화 중";
        if (mode != null && mode.flag("isCallingStatus") == 1) return "통화 중";
        if (mode != null && mode.flag("isRearViewOn") == 1) return "후진 카메라 화면";
        return null;
    }

    private void aaWakeFinish(String result, String logText) {
        aaWakeResult = result; log("AA 깨우기: " + logText);
        if (linkActive || result.startsWith("연결됨") || result.equals("이미 연결됨") || result.equals("그만둠")) return;
        String why = result.equals("폰 없음") ? "휴대폰이 블루투스로 붙지 않음"
                   : result.equals("AA 설정 꺼짐") ? "순정 안드로이드 오토 설정이 꺼져 있음"
                   : result.equals("대상 없음") ? "자동 연결할 휴대폰 기록이 없음"
                   : result.equals("서비스 없음") ? "순정 폰 프로젝션 서비스가 없음"
                   : result.equals("연결 안 됨") ? "연결을 요청했지만 붙지 않음"
                   : result.equals("호출 실패") ? "연결 요청이 실패함"
                   : result.equals("오류") ? "자동 연결 보조가 오류로 멈춤"
                   : "자동 연결 보조: " + result;
        putInfo("state-aa", "연결 안 됨 — " + why);
    }

    // 계속해도 되는가(시동·삭제·핫스팟). 핫스팟이 잠깐 꺼졌으면 다시 켜질 때까지(최대 30초) 기다린다. 안 되면 이유
    // 바로 그만둘 일(삭제·시동 꺼짐)만 — 바인더를 부르지 않아 대기 루프 안에서 써도 가볍다
    private boolean aaStopNow(boolean manual) { return stopRequested() || (!manual && accStoppedShared); }
    private String aaWakeBlocker(boolean manual) {
        if (stopRequested()) return "패키지 삭제 진행";
        if (!manual && accStoppedShared) return "시동 꺼짐";
        long waitStart = now();
        while (apState() != AP_ENABLED) {
            if (now() - waitStart >= aaApBackWaitMs) return "핫스팟이 켜져 있지 않음(상태 " + apState() + ")";
            if (stopRequested() || (!manual && accStoppedShared)) return "시동 꺼짐 또는 삭제";
            sleep(aaPollMs);
        }
        return null;
    }
    // 정해진 시간 동안 AA 세션이 생기는지 본다
    private boolean aaWaitSession(SystemInterface projection, long timeoutMs) {
        long waitStart = now();
        while (now() - waitStart < timeoutMs) {
            if (aaSessionActive(projection)) return true;
            if (stopRequested() || accStoppedShared) return false;
            sleep(aaPollMs);
        }
        return aaSessionActive(projection);
    }
    // connectPP 뒤 최대 30초 지켜봄. AA 앱이 "준비 안 된 기기"라고 하거나, 12초 안에 폰에 Wi-Fi 연결 요청을 보내지 않으면
    // (logcat 기록이 되는 경우만) 기다리지 않고 다음 단계로
    private boolean aaWatchAfterConnect(SystemInterface projection, AaLogWatcher watcher, long seqBefore) {
        long watchStart = now();
        while (now() - watchStart < aaWatchMs) {
            if (aaSessionActive(projection)) return true;
            if (stopRequested() || accStoppedShared) return false;
            if (watcher.notReadySeq > seqBefore) { log("AA 깨우기: AA 앱이 '준비되지 않은 기기'로 답함 — 다음 단계로"); return false; }
            if (watcher.running && watcher.seq > 0 && watcher.startRequestSeq <= seqBefore && now() - watchStart >= aaNoReactionMs) {
                log("AA 깨우기: " + (aaNoReactionMs / 1000) + "초 안에 AA 앱이 폰에 Wi-Fi 연결 요청을 보내지 않음 — 다음 단계로"); return false;
            }
            sleep(aaPollMs);
        }
        return aaSessionActive(projection);
    }
    private boolean aaConnectPP(SystemInterface projection, String phone, int attempt) {
        return aaConnectPP(projection, phone, attempt + "회째");
    }
    private boolean aaConnectPP(SystemInterface projection, String phone, String label) {
        try {
            projection.call("connectPP", new Class<?>[] { int.class, String.class, String.class, int.class }, PP_TYPE_AA, phone, null, 1);
            log("AA 깨우기: 순정 프로젝션에 AA 연결 요청(connectPP " + label + ", 폰 " + maskBtAddress(phone) + ")");
            return true;
        } catch (Throwable failed) { log("AA 깨우기: connectPP 호출 실패 — " + rootCause(failed)); return false; }
    }
    // 빠른 첫 연결 시도 뒤: 세션이 생기면 성공. "준비되지 않은 기기"·반응 없음이면 실패(PP 시작을 기다려 보통 방식으로 다시)
    private boolean aaWatchEarly(SystemInterface projection, AaLogWatcher watcher, long seqBefore) {
        long watchStart = now(), limit = aaEarlyWatchMs;
        while (now() - watchStart < limit) {
            if (aaSessionActive(projection)) return true;
            if (stopRequested() || accStoppedShared) return false;
            if (watcher.notReadySeq > seqBefore) { log("AA 깨우기: 빠른 시도에 AA 앱이 '준비되지 않은 기기'로 답함 — 폰 프로젝션 시작을 기다려 다시"); return false; }
            if (watcher.startRequestSeq > seqBefore && limit < aaWatchMs) limit = aaWatchMs;   // 폰에 Wi-Fi 연결 요청을 보냄 → 연결 중이니 보통 요청처럼 결과를 기다림
            long seen = watcher.eventSeq;
            watcher.awaitChange(seen, Math.min(aaPollMs, 200));
            sleep(Math.min(aaMinLoopMs, 200));                        // 줄이 몰려도 바인더 확인이 폭주하지 않게
        }
        if (aaSessionActive(projection)) return true;
        log("AA 깨우기: 빠른 시도가 " + (limit / 1000) + "초 안에 이어지지 않음 — 폰 프로젝션 시작을 기다려 다시");
        return false;
    }
    static String rootCause(Throwable failed) {
        while (failed.getCause() != null && failed.getCause() != failed) failed = failed.getCause();
        return failed.toString();
    }

    // 부팅 완료 때: AA 기록(logcat)을 켜고(놓친 "준비" 신호·폰 블루투스 연결·끊김 원인을 봐 둠),
    // AA 깨우기가 켜져 있으면 순정 AA 설정·폰 기록을 미리 읽는다
    void startAaPrefetch() {
        ensureLogWatcher();
        if (aaWakeOff()) return;
        Thread prefetch = new Thread("aa-prefetch") { public void run() {
            try {
                aaSettingPrefetched = exec("settings", "get", "system", "androidauto_information").trim();
                aaPhonesPrefetched = loadAutoConnectAaPhones();
            } catch (Throwable ignored) { }
            finally { aaPrefetchDone = true; }
        } };
        prefetch.setDaemon(true); aaPrefetchThread = prefetch; prefetch.start();
    }
    // AA 기록이 돌고 있지 않으면 새로 켠다(시동 주기마다). 새로 켠 기록도 버퍼의 지난 줄부터 읽는다
    synchronized AaLogWatcher ensureLogWatcher() {
        AaLogWatcher watcher = aaWatcher;
        if (watcher == null || !watcher.running) { watcher = new AaLogWatcher(); aaWatcher = watcher; watcher.start(); }
        return watcher;
    }

    // 핫스팟 준비 완료 때 감시 루프가 부른다(시동 한 번에 1회, 따로 스레드)
    void startAaWake(String why) {
        if (aaWakeCycleDone || aaWakeRunning) return;
        aaWakeCycleDone = true;
        if (aaWakeOff()) { aaWakeResult = "끔"; log("AA 깨우기: 꺼 둠(" + aaWakeOffWhere() + ") — 하지 않음"); return; }
        aaWakeRunning = true;
        final String reason = why;
        Thread worker = new Thread("aa-wake") { public void run() {
            try { aaWakeSequence(reason, false); }
            catch (Throwable unexpected) { aaWakeFinish("오류", "오류로 멈춤 — " + rootCause(unexpected)); }
            finally { aaWakeRunning = false; }
        } };
        worker.setDaemon(true); worker.start();
    }

    // 동글이 다시 잡혀 핫스팟이 돌아왔을 때 감시 루프가 부른다. AA 가 안 붙어 있으면 AA 깨우기를 한 번 더(시동 한 번에 aaRewakeMax 번까지)
    void startAaRewake() {
        if (aaWakeRunning) return;                                    // 첫 회가 아직 도는 중이면 그쪽에 맡기고, 끝난 뒤 다시 본다
        if (!aaWakeCycleDone) { dongleReturnedAt = -1; startAaWake("핫스팟 준비 완료"); return; }
        if (linkActive || projectionActive()) {                       // 붙어 있음 — 동글이 빠지기 전 연결이 아직 정리되지 않았을 수도 있어 잠시 더 본다
            if (linkStartedAt > dongleReturnedAt || now() - dongleReturnedAt >= aaRewakePendingMs) dongleReturnedAt = -1;
            return;
        }
        dongleReturnedAt = -1;
        if (aaWakeOff()) return;                                      // 꺼 둔 것은 첫 회 때 이미 기록함
        if (aaRewakeCount >= aaRewakeMax) {
            log("AA 깨우기: 동글이 다시 잡혔지만 이번 시동에 이미 " + aaRewakeMax + "번 다시 함 — 순정에 맡김"); return;
        }
        aaRewakeCount++;
        AaLogWatcher watcher = ensureLogWatcher();
        watcher.linkOnly = false;                                     // 다시 붙는 과정을 기록
        aaWakeBaselineSeq = watcher.seq;
        aaRewaking = true; aaWakeRunning = true;
        final String reason = "동글이 다시 잡혀 핫스팟이 돌아옴 — 이번 시동 " + aaRewakeCount + "번째 다시";
        Thread worker = new Thread("aa-wake") { public void run() {
            try { aaWakeSequence(reason, false); }
            catch (Throwable unexpected) { aaWakeFinish("오류", "오류로 멈춤 — " + rootCause(unexpected)); }
            finally { aaRewaking = false; aaWakeBaselineSeq = 0; aaWakeRunning = false; }
        } };
        worker.setDaemon(true); worker.start();
    }

    // AA 깨우기 순서. manual: 시동 확인·순정 유예 없이 바로(시험용 aa-wake 모드)
    //   콜드 부팅 때 폰이 블루투스로 붙으면 AA 앱(GPM)이 폰 프로젝션에 "준비 1" 신호를 보내는데, 폰 프로젝션이 아직
    //   뜨지 않았으면 그 신호를 놓치고 순정은 다시 보내지 않는다. 폰 프로젝션이 그 신호를 받았다면 할 일
    //   (PPManager.connectPP(2, 폰 주소))을 우리가 대신 부른다. 폰이 준비되기 전 요청은 소용없으므로 신호를 기다린다.
    void aaWakeSequence(String why, boolean manual) {
        aaWakeResult = "진행 중";
        log("AA 깨우기: 시작(" + why + ")");
        AaLogWatcher watcher = ensureLogWatcher();
        aaWakeSteps(manual, watcher);
    }

    private void aaWakeSteps(boolean manual, AaLogWatcher watcher) {
        // 1) 순정 프로젝션 서비스(바인더)
        long waitStart = now();
        SystemInterface projection;
        while ((projection = SystemInterface.get(PP_SERVICE, PP_INTERFACE)) == null) {
            if (stopRequested()) { aaWakeFinish("그만둠", "패키지 삭제 진행 — 그만둠"); return; }
            if (now() - waitStart >= aaServiceWaitMs) { aaWakeFinish("서비스 없음", "순정 프로젝션 서비스(" + PP_SERVICE + ")를 찾지 못해 그만둠"); return; }
            sleep(aaPollMs);
        }
        if (aaSessionActive(projection)) { aaWakeFinish("이미 연결됨", "AA 가 이미 연결됨 — 할 일 없음"); return; }
        // 2) 순정 AA 설정, 연결할 폰(순정 기록에서 자동 연결이 켜진 AA 폰)
        Thread prefetch = aaPrefetchThread;
        if (prefetch != null && !aaPrefetchDone) { try { prefetch.join(5000); } catch (InterruptedException ignored) { } }
        boolean usePrefetch = aaPrefetchDone && prefetch != null && !manual;
        aaPrefetchThread = null;                                      // 미리 읽은 값은 부팅 첫 회만(다음 시동엔 새로 읽음)
        String aaSetting = usePrefetch && aaSettingPrefetched != null ? aaSettingPrefetched
                : exec("settings", "get", "system", "androidauto_information").trim();
        if ("0".equals(aaSetting)) { aaWakeFinish("AA 설정 꺼짐", "순정 설정에서 Android Auto 가 꺼져 있어 하지 않음"); return; }
        List<String> aaPhones = usePrefetch && aaPhonesPrefetched != null ? aaPhonesPrefetched : loadAutoConnectAaPhones();
        if (aaPhones == null) log("AA 깨우기: 순정 폰 기록을 읽지 못함 — 블루투스로 붙은 폰으로 시도");
        else if (aaPhones.isEmpty()) { aaWakeFinish("대상 없음", "자동 연결이 켜진 AA 폰 기록이 없어 하지 않음"); return; }
        log("AA 깨우기: " + aaDiagnostics(projection, watcher, pickAaPhone(aaPhones, connectedBtDevices(projection, watcher), watcher.btConnectedPrefix)));
        boolean logcatWorks = watcher.running || watcher.seq > 0;
        if (manual || !logcatWorks) { aaWakeBlind(manual, watcher, projection, aaPhones); return; }
        // 3) 폰이 블루투스로 붙어 AA 앱이 "준비 1"을 보내기를 기다린다(이 차에서 부팅 뒤 40~80초).
        //    준비 신호가 폰 프로젝션 시작보다 먼저 왔으면(놓침) 시작 0.5초 뒤 바로, 뒤에 왔으면 순정에 4초를 주고 요청
        if (aaRewaking) log("AA 깨우기: 순정에 " + (aaStockGraceMs / 1000) + "초를 먼저 주고, 그래도 안 붙으면 연결 요청(최대 " + (aaPhoneWaitMs / 1000) + "초)");
        else log("AA 깨우기: 폰이 블루투스로 붙어 AA 준비 신호가 오기를 기다림(최대 " + (aaPhoneWaitMs / 1000) + "초) — 신호를 놓치면 바로 연결 요청");
        SystemInterface mode = SystemInterface.get(MODE_SERVICE, MODE_INTERFACE);
        long eventWaitStart = now(), handledReadySeq = 0;
        long earlyTriedSeq = 0, earlyIgnoreSeq = 0;                   // 빠른 첫 연결 시도를 한 준비 신호, 그 시도가 일으킨 줄의 끝
        boolean earlyRequested = false;                               // 빠른 첫 연결 요청을 실제로 보냈는가
        int attempts = 0;
        boolean sppAsked = false, stockLogged = false;
        while (true) {
            long loopSeq = watcher.eventSeq, wakeDeadline = -1;
            if (aaSessionActive(projection)) {
                if (attempts > 0) aaWakeFinish("연결됨", "AA 연결됨(연결 요청 " + attempts + "회째)");
                else if (earlyRequested) aaWakeFinish("연결됨", "AA 연결됨(빠른 첫 연결 시도 뒤 늦게 이어짐)");
                else aaWakeFinish("연결됨(순정)", "순정이 스스로 AA 를 연결함");
                return;
            }
            String blocker = aaWakeBlocker(manual);
            if (blocker != null) { aaWakeFinish("그만둠", blocker + " — 그만둠"); return; }
            if (now() - eventWaitStart >= aaPhoneWaitMs) {
                if (watcher.readySentSeq == 0) aaWakeFinish("폰 없음", (aaPhoneWaitMs / 1000) + "초 동안 폰의 AA 준비 신호가 없어 그만둠(폰 블루투스 연결이 안 됨)");
                else aaWakeFinish("연결 안 됨", "연결되지 않음 — 이번 시동에는 더 시도하지 않음");
                return;
            }
            long readySeq = watcher.readySentSeq, runningSeq = watcher.ppRunningSeq;
            if (readySeq > handledReadySeq) {
                long after = Math.max(Math.max(Math.max(readySeq, runningSeq), aaWakeBaselineSeq), earlyIgnoreSeq);   // 다시 깨우기는 동글이 돌아온 뒤, 빠른 시도 뒤의 "연결 시작"만 본다
                boolean stockStarted = watcher.stockConnectSeq > after || watcher.startRequestSeq > after;
                boolean missed = runningSeq > readySeq;               // 준비 신호가 폰 프로젝션 시작보다 먼저 → 놓침
                long sinceSignal = now() - (missed ? watcher.ppRunningAt : watcher.readySentAt);
                boolean act;
                if (stockStarted) {
                    act = false; handledReadySeq = readySeq;
                    if (!stockLogged) { log("AA 깨우기: 순정이 연결을 시작함 — 결과를 기다림"); stockLogged = true; }
                } else if (runningSeq == 0) {
                    // 폰 프로젝션이 아직 안 뜸: 빠른 첫 연결 시도(설정)를 한 번 해 보고, 안 되면 시작 줄을 기다린다
                    if (!manual && !aaRewaking && readySeq != earlyTriedSeq && settingOn("fast-first")) {
                        long earlyAt = watcher.readySentAt + aaEarlyDelayMs;
                        if (now() < earlyAt) wakeDeadline = earlyAt;
                        else {
                            earlyTriedSeq = readySeq;
                            String busy = aaBusyReason(projection, mode);
                            String phone = busy == null ? pickAaPhone(aaPhones, connectedBtDevices(projection, watcher), watcher.btConnectedPrefix) : null;
                            if (busy != null) log("AA 깨우기: " + busy + " — 빠른 첫 연결 시도는 건너뜀");
                            else if (phone == null) log("AA 깨우기: 연결할 폰 주소를 몰라 빠른 첫 연결 시도는 건너뜀");
                            else {
                                log("AA 깨우기: 폰 준비 신호 직후 바로 연결 요청(빠른 첫 연결 시도 — 순정 폰 프로젝션이 아직 안 뜸)");
                                long seqBefore = watcher.seq;
                                earlyRequested = aaConnectPP(projection, phone, "빠른 시도");
                                if (earlyRequested && aaWatchEarly(projection, watcher, seqBefore)) {
                                    aaWakeFinish("연결됨", "AA 연결됨(빠른 첫 연결 시도)"); return;
                                }
                                earlyIgnoreSeq = watcher.seq;
                            }
                            continue;
                        }
                    }
                    act = now() - watcher.readySentAt >= 10000 && processRunning(PP_PROCESS);   // 시작 줄을 못 본 경우
                } else {
                    long settle = missed ? aaRunningSettleMs : aaStockGraceMs;
                    act = sinceSignal >= settle;
                    if (!act) wakeDeadline = now() + (settle - sinceSignal);   // 정해 둔 때 바로 깨어나게
                }
                if (act && aaRewaking && now() - eventWaitStart < aaStockGraceMs) {   // 다시 깨우기: 핫스팟이 돌아온 뒤 순정에 몇 초를 먼저 준다
                    act = false; wakeDeadline = eventWaitStart + aaStockGraceMs;
                }
                if (act) {
                    handledReadySeq = readySeq;
                    String busy; long busyStart = now(); boolean busyLogged = false;
                    while (!aaStopNow(manual) && (busy = aaBusyReason(projection, mode)) != null && now() - busyStart < aaBusyWaitMs) {
                        if (!busyLogged) { log("AA 깨우기: " + busy + " — 끝나면 시도"); busyLogged = true; }
                        sleep(aaPollMs);
                    }
                    if (aaStopNow(manual) || aaSessionActive(projection)) continue;   // 위에서 그만두거나 결과를 적음
                    if (attempts >= aaMaxConnects) { aaWakeFinish("연결 안 됨", "연결 요청 " + attempts + "회로 연결되지 않음 — 그만둠"); return; }
                    String phone = pickAaPhone(aaPhones, connectedBtDevices(projection, watcher), watcher.btConnectedPrefix);
                    if (phone == null) { log("AA 깨우기: 연결할 폰 주소를 모름 — 순정에 맡김"); continue; }
                    log("AA 깨우기: " + (aaRewaking ? "핫스팟이 돌아온 뒤 " + (aaStockGraceMs / 1000) + "초 동안 순정이 연결하지 않음 — 연결 요청"
                                         : missed ? "폰 프로젝션이 AA 앱의 준비 신호를 놓침 — 바로 연결 요청"
                                                  : "준비 신호 뒤 " + (aaStockGraceMs / 1000) + "초 동안 순정이 연결하지 않음 — 연결 요청"));
                    long seqBefore = watcher.seq;
                    attempts++;
                    if (aaConnectPP(projection, phone, attempts) && aaWatchAfterConnect(projection, watcher, seqBefore)) {
                        aaWakeFinish("연결됨", "AA 연결됨(연결 요청 " + attempts + "회째)"); return;
                    }
                    if (watcher.notReadySeq > seqBefore && !sppAsked && !aaStopNow(manual)) {   // AA 앱이 채널이 없다고 함 → 블루투스 채널 다시 요청, 새 준비 신호를 기다림
                        sppAsked = true;
                        try { projection.call("requestConnectSPP", new Class<?>[] { String.class }, phone); log("AA 깨우기: 폰과의 블루투스 채널(SPP) 다시 요청 — 새 준비 신호를 기다림"); }
                        catch (Throwable failed) { log("AA 깨우기: requestConnectSPP 호출 실패 — " + rootCause(failed)); }
                    }
                }
            }
            long waitMs = aaPollMs;
            if (wakeDeadline > 0) waitMs = Math.max(10, Math.min(waitMs, wakeDeadline - now()));
            if (watcher.eventSeq != loopSeq) sleep(Math.min(aaMinLoopMs, waitMs));   // 이번 반복 중에 사건이 또 생겼으면 잠깐만 쉬고 다시 봄
            else watcher.awaitChange(loopSeq, waitMs);                // 새 사건(준비·시작·결과 줄)이 오면 바로 깨어남
        }
    }

    // logcat 을 못 읽는 경우(또는 수동 시험): 신호 없이 연결 요청 → 안 되면 블루투스 채널 다시 요청 → 1회 더
    private void aaWakeBlind(boolean manual, AaLogWatcher watcher, SystemInterface projection, List<String> aaPhones) {
        String phone = pickAaPhone(aaPhones, connectedBtDevices(projection, watcher), watcher.btConnectedPrefix);
        if (phone == null) { aaWakeFinish("폰 없음", "연결할 폰을 찾지 못함"); return; }
        if (!manual) log("AA 깨우기: logcat 을 읽지 못해 신호 없이 시도");
        for (int attempt = 1; attempt <= 2; attempt++) {
            String blocker = aaWakeBlocker(manual);
            if (blocker != null) { aaWakeFinish("그만둠", blocker + " — 그만둠"); return; }
            if (aaSessionActive(projection)) { aaWakeFinish("연결됨(순정)", "순정이 스스로 AA 를 연결함"); return; }
            long seqBefore = watcher.seq;
            if (!aaConnectPP(projection, phone, attempt)) { aaWakeFinish("호출 실패", "순정 프로젝션 호출이 안 돼 그만둠"); return; }
            if (aaWatchAfterConnect(projection, watcher, seqBefore)) { aaWakeFinish("연결됨", "AA 연결됨(연결 요청 " + attempt + "회째)"); return; }
            if (attempt == 1) {
                if (aaStopNow(manual)) continue;                      // 다음 바퀴 처음에서 그만둠을 적음
                try { projection.call("requestConnectSPP", new Class<?>[] { String.class }, phone); log("AA 깨우기: 폰과의 블루투스 채널(SPP) 다시 요청"); }
                catch (Throwable failed) { log("AA 깨우기: requestConnectSPP 호출 실패 — " + rootCause(failed)); }
                if (aaWaitSession(projection, manual ? 0 : aaSppWaitMs)) { aaWakeFinish("연결됨", "AA 연결됨(블루투스 채널 다시 요청 뒤)"); return; }
            }
        }
        aaWakeFinish("연결 안 됨", "연결되지 않음 — 이번 시동에는 더 시도하지 않음");
    }

    // ---------------------------------------------------------------- AA 연결 감시(끊김 기록)
    // 무선 AA 세션(TCP 40515·7000)이 생기고 끊기는 때를 기록한다. 시동이 켜져 있고 핫스팟이 켜진 채 끊기면 "끊김"으로 세고,
    // 그때의 커널 메시지(동글·USB·wlan0)를 같이 남긴다(커널 버퍼는 오래 달리면 덮여 사라지므로)
    private boolean linkActive;
    private long logWatcherStartedAt = -1;
    private long linkSince = -1, linkLostAt = -1, linkKernelMark = -1;
    private long linkStartedAt = -1;                                  // 연결이 (끊긴 뒤 다시) 시작된 때(짧은 끊김으로는 바뀌지 않음)
    private String linkConnection = "";                               // 마지막으로 본 무선 AA TCP 연결(다시 붙으면 바뀜)
    private long linkConnectionSince = -1;                            // 그 연결을 처음 본 때
    private long lastDropCountedAt = -1;                              // 마지막으로 센 끊김이 시작된 때
    private long sessionDropHandledAt = -1;                           // 이미 따져 본 순정 끊김 줄의 때
    private volatile int linkDrops;
    private volatile String linkState = "없음";
    private String repairSkipped;                                     // 자동 복구를 꺼 둬서 건너뛴 이유(같은 이유는 한 번만 기록)
    static long linkLostConfirmMs = 3000;
    static long kernelWindowMs = 60000;                               // 끊김 때 커널 줄은 이만큼 안의 것만
    // 끊김 진단: AA 연결 중 동글 수치를 1초마다 메모리에만 담아 두고, 끊기면 직전 구간을 표로 남긴다
    static long linkSampleEveryMs = 1000, linkDumpBeforeMs = 12000, linkDumpAfterMs = 3000;
    static int linkSampleKeep = 30, linkDumpMax = 20;
    static final class LinkSample {
        long time;
        long rxPackets = -1, txPackets = -1;                         // 폰에서 받은·폰으로 보낸 데이터 패킷 누계(모르면 -1)
        long rssi = Long.MIN_VALUE, strength = -1;                    // 수신 신호(rssi, 세기 %)
        long sleepQueue = -1, txQueue = -1;                           // 폰이 절전이라 쌓아 둔 패킷, 보내려고 기다리는 패킷
        int cpuBusy = -1;                                             // 헤드유닛 CPU 사용률 %(앞 표본과의 차이)
        String txRate = "";
    }
    private final java.util.ArrayDeque<LinkSample> linkSamples = new java.util.ArrayDeque<LinkSample>();
    private long linkSampledAt = -1, cpuTotalPrev = -1, cpuIdlePrev = -1;
    private int linkDumps;                                            // 이번 시동에 남긴 동글 수치 표 수
    // 짧은 끊김: 연결 감시에 1초 이상 안 보였다가 3초 안에 다시 보이거나, 순정 기록에 끊김이 있는데 감시에는 계속 붙어 있던 경우
    static long shortDropMinMs = 1000, sessionDropMergeMs = 10000, sessionDropSettleMs = 5000, sessionDropMatchMs = 5000;
    static long sessionDropGiveUpMs = 20000;                          // 순정 끊김 줄 뒤에도 같은 연결이 이만큼 이어지면 끊김이 아님
    static long linkOnlyAfterMs = 60000;                              // 연결이 이만큼 이어지면 기록을 끊김 원인 줄만으로
    static String spanText(long ms) {
        long seconds = Math.max(0, ms) / 1000;
        return seconds >= 60 ? (seconds / 60) + "분 " + (seconds % 60) + "초" : seconds + "초";
    }
    String linkInfoPrefix() {
        return "연결됨".equals(aaWakeResult) ? "연결됨(자동 연결 보조)" : "연결됨(순정)";
    }
    void trackLink(long time, int state) {
        if (linkActive && settingOn("link-log")) sampleLink(time);   // 끊김 원인 기록이 켜져 있을 때만
        String connection = projectionConnection();
        boolean active = connection != null;
        if (active && !connection.equals(linkConnection)) { linkConnection = connection; linkConnectionSince = time; }
        if (active) {
            AaLogWatcher watcher = aaWatcher;
            if (!linkActive) {
                linkLostAt = -1;
                linkActive = true; linkSince = time; linkStartedAt = time; linkState = "연결됨";
                linkSamples.clear(); linkSampledAt = -1; cpuTotalPrev = -1; cpuIdlePrev = -1;   // 지난 연결의 표본과 견주지 않게
                if (watcher != null) sessionDropHandledAt = watcher.sessionDropAt;   // 지난 연결이 끊길 때 찍힌 순정 줄은 이미 처리됨
                log("AA 연결 시작" + (linkDrops > 0 ? "(다시 붙음, 이번 시동 끊김 " + linkDrops + "회)" : "") + " — 부팅 뒤 " + uptimeSeconds() + "초");
                String result = aaWakeResult;
                if (!aaWakeRunning && !result.startsWith("연결됨") && !result.equals("이미 연결됨")) aaWakeResult = "연결됨(순정)";
                putInfo("state-aa", linkInfoPrefix() + (linkDrops > 0 ? " · 이번 시동 끊김 " + linkDrops + "회" : ""));
                if (watcher != null) watcher.keepAlive(aaLogKeepMs);
            } else if (linkLostAt >= 0) {
                long lossStart = linkLostAt, lostMs = time - linkLostAt;    // 3초 확인 전에 다시 보임
                linkLostAt = -1;
                if (lostMs >= shortDropMinMs) countShortDrop(time, lossStart, "약 " + Math.max(1, Math.round(lostMs / 1000.0)) + "초 만에 다시 붙음");
            } else if (watcher != null && watcher.sessionDropAt > sessionDropHandledAt
                    && time - watcher.sessionDropAt >= sessionDropSettleMs && !accStopped && !stopRequested()
                    && (lastPowerValue == POWER_ON || lastPowerValue < 0)) {   // 시동을 끄는 중(2·6)에 찍힌 끊김 줄은 세지 않음
                long dropAt = watcher.sessionDropAt;
                boolean counted = lastDropCountedAt >= 0 && lastDropCountedAt >= dropAt - sessionDropMatchMs;   // 이 줄 무렵이나 그 뒤에 연결 감시로 이미 센 끊김
                boolean previousSession = dropAt - linkStartedAt <= sessionDropMatchMs;      // 다시 붙은 직후 찍힌 지난 연결의 끊김 줄
                boolean renewed = linkConnectionSince > linkStartedAt
                        && Math.abs(linkConnectionSince - dropAt) <= sessionDropMatchMs;   // 이 줄 무렵(앞뒤 5초) 연결이 새로 바뀜 = 틱 사이에 끊겼다 다시 붙음
                if (counted || previousSession) sessionDropHandledAt = dropAt;
                else if (renewed) { sessionDropHandledAt = dropAt; countShortDrop(time, dropAt, "순정 기록으로 확인, 바로 다시 붙음"); }
                else if (time - dropAt >= sessionDropGiveUpMs) {          // 그 사이 끊기면 아래 완전 끊김에서, 짧게 끊기면 위에서 처리됨
                    sessionDropHandledAt = dropAt;
                    log("AA 연결: 순정이 끊김 줄을 적었지만 그 무렵 연결이 끊기거나 바뀌지 않고 이어짐 — 끊김으로 세지 않음");
                }
            }
            if (watcher != null && !watcher.linkOnly && time - linkSince >= linkOnlyAfterMs && !aaWakeRunning) watcher.linkOnly = true;   // 연결 1분 뒤부터는 끊김 원인 줄만
            return;
        }
        if (!linkActive) return;
        if (linkLostAt < 0) { linkLostAt = time; return; }           // 잠깐 안 보인 것일 수 있어 3초 확인
        if (time - linkLostAt < linkLostConfirmMs) return;
        linkActive = false;
        lastDropCountedAt = linkLostAt;
        AaLogWatcher dropWatcher = aaWatcher;
        if (dropWatcher != null) sessionDropHandledAt = Math.max(sessionDropHandledAt, dropWatcher.sessionDropAt);   // 이 끊김의 순정 줄은 여기서 셈
        String held = spanText(linkLostAt - linkSince);
        if (accStopped || stopRequested()) { linkState = "없음"; log("AA 연결 끝남(시동 꺼짐, " + held + " 유지)"); return; }
        if (state != AP_ENABLED) { linkState = "끊김"; log("AA 연결 끊김 — 핫스팟 상태 " + state + "(" + held + " 유지)"); putInfo("state-aa", "끊김 — 핫스팟이 꺼져 있음"); }
        else { linkState = "끊김"; linkDrops++; log("AA 연결 끊김(이번 시동 " + linkDrops + "회째, " + held + " 유지) — 핫스팟은 켜짐, wlan0 " + (ourWlan() ? "있음" : "없음")); putInfo("state-aa", "끊김 · 이번 시동 " + linkDrops + "회"); }
        if (!settingOn("link-log")) return;                           // "끊김 원인 기록"을 꺼 두면 커널 메시지·다시 붙는 과정은 남기지 않음
        logKernelAroundDrop();
        if (state == AP_ENABLED) logLinkSamples(lastDropCountedAt);
        AaLogWatcher watcher = ensureLogWatcher();                    // 다시 붙는 과정도 기록
        watcher.keepAlive(aaLogKeepMs);
    }
    // 3초 안에 다시 붙은 끊김: 연결은 이어진 것으로 두고 횟수만 센다
    private void countShortDrop(long time, long lossStart, String how) {
        linkDrops++;
        lastDropCountedAt = lossStart;
        log("AA 연결 잠깐 끊김(이번 시동 " + linkDrops + "회째, " + how + ", 앞서 " + spanText(lossStart - linkSince) + " 유지)");
        linkSince = time;
        putInfo("state-aa", linkInfoPrefix() + " · 이번 시동 끊김 " + linkDrops + "회");
        if (settingOn("link-log")) { logKernelAroundDrop(); logLinkSamples(lossStart); }
    }
    // 커널 메시지 중 동글·USB·wlan0 줄(지난번 기록 뒤 것, 최대 12줄)
    void logKernelAroundDrop() {
        String[] lines = exec("dmesg").split("\n");
        List<String> picked = new ArrayList<String>();
        long newestMark = linkKernelMark;
        long kernelNow = kernelNowMs();                               // 못 읽으면 시각으로 거르지 않음
        for (String line : lines) {
            String lower = line.toLowerCase();
            if (!(lower.contains("wlan0") || lower.contains("rtl8") || lower.contains("rtw_") || lower.contains("usb 1-1")
                  || lower.contains("dwc_otg") || lower.contains("usb disconnect") || lower.contains("reset high-speed"))) continue;
            long mark = kernelMark(line);
            if (mark >= 0 && mark <= linkKernelMark) continue;
            if (mark >= 0 && kernelNow >= 0 && mark < kernelNow - kernelWindowMs) continue;   // 이번 끊김과 무관한 오래된 줄
            if (mark > newestMark) newestMark = mark;
            picked.add(line.trim());
        }
        linkKernelMark = newestMark;
        int from = Math.max(0, picked.size() - 12);
        if (picked.isEmpty()) log("  커널 메시지: 동글·USB·wlan0 관련 새 줄 없음");
        for (int index = from; index < picked.size(); index++) log("  커널: " + (picked.get(index).length() > 200 ? picked.get(index).substring(0, 200) : picked.get(index)));
    }
    // 동글 드라이버의 /proc 항목(폴더 이름은 드라이버마다 다름). 없으면 null
    static String driverProcDir() {
        for (String driverName : OUR_DRIVERS) {
            String dir = "/proc/net/" + driverName + "/" + WLAN;
            if (new File(root + dir).isDirectory()) return dir;
        }
        return null;
    }
    static boolean isPeerMac(String mac, String selfMac) {
        return mac.length() >= 17 && !mac.startsWith("ff:ff:ff:ff:ff:ff") && !mac.startsWith("00:00:00:00:00:00")
            && (selfMac.length() < 17 || !mac.startsWith(selfMac));   // 자기 주소를 못 읽었으면 그것으로는 거르지 않음
    }
    void sampleLink(long time) {
        if (linkSampledAt >= 0 && time - linkSampledAt < linkSampleEveryMs) return;
        boolean gap = linkSampledAt < 0 || time - linkSampledAt > linkSampleEveryMs * 5 / 2;   // 앞 표본과 이어지지 않음
        linkSampledAt = time;
        LinkSample sample = new LinkSample();
        sample.time = time;
        String dir = driverProcDir();
        if (dir != null) {
            String selfMac = readFirstLine("/sys/class/net/" + WLAN + "/address").toLowerCase();
            // all_sta_info: "sta's macaddr:" 로 시작하는 기기별 묶음(방송용·자기 자신 묶음은 뺀다)
            String[] stations = readText(dir + "/all_sta_info").split("sta's macaddr:");
            for (int index = 1; index < stations.length; index++) {
                String block = stations[index];
                if (!isPeerMac(block.trim().toLowerCase(), selfMac)) continue;
                long received = numberAfter(block, "rx_data_uc_pkts=", -1), sent = numberAfter(block, "tx_data_pkts=", -1);
                if (received >= 0) sample.rxPackets = Math.max(0, sample.rxPackets) + received;
                if (sent >= 0) sample.txPackets = Math.max(0, sample.txPackets) + sent;
                sample.sleepQueue = Math.max(sample.sleepQueue, numberAfter(block, "sleepq_len=", -1));
                long queued = 0;
                for (String queue : new String[] { "vo_q_qcnt=", "vi_q_qcnt=", "be_q_qcnt=", "bk_q_qcnt=" }) queued += Math.max(0, numberAfter(block, queue, 0));
                sample.txQueue = Math.max(sample.txQueue, queued);
            }
            String signal = readText(dir + "/rx_signal");
            sample.rssi = numberAfter(signal, "rssi:", Long.MIN_VALUE);
            sample.strength = numberAfter(signal, "signal_strength:", -1);
            String txInfo = readText(dir + "/tx_info_msg");
            String[] peers = txInfo.split("macaddr=");
            for (int index = 1; index < peers.length && sample.txRate.length() == 0; index++)
                if (isPeerMac(peers[index].trim().toLowerCase(), selfMac)) sample.txRate = valueAfter(peers[index], "Tx_Data_Rate=");
        }
        String cpu = readFirstLine("/proc/stat");                     // "cpu  user nice system idle iowait irq softirq ..."
        if (cpu.startsWith("cpu ")) {
            String[] fields = cpu.substring(4).trim().split("\\s+");
            long total = 0, idle = 0;
            for (int index = 0; index < fields.length; index++) {
                try { long value = Long.parseLong(fields[index]); total += value; if (index == 3 || index == 4) idle += value; } catch (Exception notNumber) { }
            }
            if (!gap && cpuTotalPrev >= 0 && total > cpuTotalPrev) sample.cpuBusy = (int) (100 * ((total - cpuTotalPrev) - (idle - cpuIdlePrev)) / (total - cpuTotalPrev));
            cpuTotalPrev = total; cpuIdlePrev = idle;
        }
        linkSamples.addLast(sample);
        while (linkSamples.size() > linkSampleKeep) linkSamples.removeFirst();
    }
    // 앞 표본과의 차이. 모르거나, 표본 사이가 벌어졌거나, 재접속으로 누계가 처음부터 다시 세어지면 "-"
    static String deltaText(LinkSample sample, LinkSample previous, boolean received) {
        if (previous == null || sample.time - previous.time > linkSampleEveryMs * 5 / 2) return "-";
        long now = received ? sample.rxPackets : sample.txPackets, before = received ? previous.rxPackets : previous.txPackets;
        return now < 0 || before < 0 || now < before ? "-" : String.valueOf(now - before);
    }
    // 끊김 시작 전후의 동글 수치를 표로 남긴다(끊김 원인 기록이 켜져 있을 때)
    void logLinkSamples(long lossStart) {
        if (lossStart < 0) return;
        if (linkDumps >= linkDumpMax) {
            if (linkDumps == linkDumpMax) { linkDumps++; log("  동글 수치: 이번 시동에 " + linkDumpMax + "번 남겨 더 적지 않음"); }
            return;
        }
        LinkSample previous = null;
        List<String> rows = new ArrayList<String>();
        boolean markedStart = false, anyDriverValue = false, anyCpuValue = false;
        int rxStalled = 0, txStalled = 0, judged = 0, cpuPeak = -1;
        long sleepPeak = -1, strengthLow = -1;
        for (LinkSample sample : linkSamples) {
            if (sample.time > lossStart + linkDumpAfterMs) break;
            if (sample.time < lossStart - linkDumpBeforeMs) { previous = sample; continue; }
            String received = deltaText(sample, previous, true);
            String sent = deltaText(sample, previous, false);
            if (sample.rxPackets >= 0 || sample.rssi != Long.MIN_VALUE) anyDriverValue = true;
            if (sample.cpuBusy >= 0) anyCpuValue = true;
            double offset = (sample.time - lossStart) / 1000.0;            // 끊김을 처음 본 때로부터 초(소수 한 자리: 앞뒤가 반올림으로 섞이지 않게)
            String mark = "";
            if (!markedStart && sample.time >= lossStart) { mark = "  ◀ 끊김"; markedStart = true; }
            rows.add(String.format(java.util.Locale.US, "    %+5.1f초  받음 %5s  보냄 %5s  신호 %s  속도 %s  절전대기 %s  보낼대기 %s  CPU %s%s",
                    offset, received, sent,
                    sample.rssi == Long.MIN_VALUE ? "-" : sample.rssi + (sample.strength >= 0 ? "(" + sample.strength + "%)" : ""),
                    sample.txRate.length() == 0 ? "-" : sample.txRate,
                    sample.sleepQueue < 0 ? "-" : String.valueOf(sample.sleepQueue),
                    sample.txQueue < 0 ? "-" : String.valueOf(sample.txQueue),
                    sample.cpuBusy < 0 ? "-" : sample.cpuBusy + "%", mark));
            // 요약: 끊김을 처음 본 때 직전 4초(끊긴 뒤 표본은 0 이 당연해 넣지 않음)
            boolean continuous = previous != null && sample.time - previous.time <= linkSampleEveryMs * 5 / 2;
            if (continuous && sample.time >= lossStart - 4000 && sample.time < lossStart) {
                judged++;
                if ("0".equals(received)) rxStalled++;
                if ("0".equals(sent)) txStalled++;
                sleepPeak = Math.max(sleepPeak, sample.sleepQueue);
                if (sample.strength >= 0) strengthLow = strengthLow < 0 ? sample.strength : Math.min(strengthLow, sample.strength);
                cpuPeak = Math.max(cpuPeak, sample.cpuBusy);
            }
            previous = sample;
        }
        linkDumps++;
        if (rows.isEmpty()) { log("  동글 수치: 끊기기 전 표본 없음"); return; }
        if (!anyDriverValue && !anyCpuValue) { log("  동글 수치: 읽을 수 있는 값이 없음(드라이버 진단 항목 없음)"); return; }
        if (!anyDriverValue) log("  동글 수치: 이 드라이버에서 송수신 값을 읽지 못함 — CPU 만 남김");
        log("  동글 수치(1초 간격, 받음·보냄 = 폰과 주고받은 데이터 패킷 수):");
        for (String row : rows) log(row);
        if (judged > 0) {
            String summary = (anyDriverValue ? ", 받음 0 이 " + rxStalled + "초, 보냄 0 이 " + txStalled + "초" : "")
                + (sleepPeak >= 0 ? ", 절전대기 최대 " + sleepPeak : "") + (strengthLow >= 0 ? ", 신호 세기 최저 " + strengthLow + "%" : "")
                + (cpuPeak >= 0 ? ", CPU 최고 " + cpuPeak + "%" : "");
            if (summary.length() > 0) log("  요약(참고): 끊기기 직전 " + judged + "초" + summary);
        }
    }
    // "<6>[  684.759534] ..." → 684759 (밀리초), 못 읽으면 -1
    static long kernelMark(String line) {
        int open = line.indexOf('['), close = line.indexOf(']');
        if (open < 0 || close < open) return -1;
        try { return (long) (Double.parseDouble(line.substring(open + 1, close).trim()) * 1000); } catch (Exception notStamp) { return -1; }
    }

    // ---------------------------------------------------------------- 상태(상태 앱용, 비밀 값 없음)
    void printStatus() throws Exception {
        // 바인더(순정 Wi-Fi·전원 서비스)가 멈춰도 상태 확인이 쌓이지 않게 10초 뒤 스스로 끝낸다
        Thread watchdog = new Thread() { public void run() {
            try { Thread.sleep(10000); } catch (InterruptedException finished) { return; }
            System.out.println("status_timeout=1"); System.out.flush(); Runtime.getRuntime().halt(2);
        } };
        watchdog.setDaemon(true); watchdog.start();
        connect();
        System.out.print(statusText(hostapdRunning(), isGated(), accOff(), accKnown));
        System.out.flush();
    }

    // 상태 줄(상태 앱·status.sh 용, 비밀 값 없음). 단어는 공백으로 나뉘므로 값 안의 공백은 _ 로 바꾼다
    String statusText(boolean hostapd, boolean gated, boolean off, boolean known) {
        StringBuilder text = new StringBuilder();
        text.append("ap_state=").append(apState()).append(" ap_mode=").append(apMode()).append(" wifi_state=").append(wifiState()).append('\n');
        try {
            Object config = call("getWifiApConfiguration");
            if (config != null) {
                BitSet keyManagement = (BitSet) config.getClass().getField("allowedKeyManagement").get(config);
                String psk = (String) config.getClass().getField("preSharedKey").get(config);
                boolean wpa2 = keyManagement != null && keyManagement.get(KEY_MGMT_WPA2_PSK);
                boolean pskValid = psk != null && psk.length() >= 8 && psk.length() <= 63;
                text.append("security=").append(wpa2 ? "WPA2-PSK" : "WPA2아님").append(" psk_len_ok=").append(pskValid ? 1 : 0).append('\n');
            } else text.append("security=설정없음\n");
        } catch (Throwable unreadable) { text.append("security=확인불가\n"); }
        text.append("hostapd=").append(hostapd ? 1 : 0).append(" projection=").append(projectionActive() ? 1 : 0)
            .append(" clients=").append(clientCount()).append(" hal_gated=").append(gated ? 1 : 0).append('\n');
        text.append("acc_off=").append(known ? (off ? "1" : "0") : "?").append(" acc_from=").append(accSource.replace(' ', '_')).append('\n');
        text.append("aa_wake=").append(aaWakeResult.replace(' ', '_')).append('\n');
        text.append("aa_link=").append(linkState.replace(' ', '_')).append(" aa_drops=").append(linkDrops).append('\n');
        return text.toString();
    }

    // 데몬이 5초마다 상태를 메모리(tmpfs /dev)에 적어 둔다 → 상태 화면은 VM 을 새로 띄우지 않고 이것만 읽는다
    static final String SNAPSHOT_FILE = "/dev/.danpungwifi-apd.status";
    private long snapshotWrittenAt = -1;
    void writeSnapshot() {
        long time = now();
        if (snapshotWrittenAt >= 0 && time - snapshotWrittenAt < 5000) return;
        snapshotWrittenAt = time;
        try {
            String stamp = uptimeSeconds();
            int dot = stamp.indexOf('.');
            String body = "snapshot_up=" + (dot > 0 ? stamp.substring(0, dot) : stamp) + "\n"
                    + statusText(hostapdCached(time), halGated, accStopped, accKnown);
            File temporary = new File(root + SNAPSHOT_FILE + ".tmp");
            FileOutputStream output = new FileOutputStream(temporary);
            try { output.write(body.getBytes("UTF-8")); } finally { output.close(); }
            temporary.setReadable(true, false);
            if (!temporary.renameTo(new File(root + SNAPSHOT_FILE))) temporary.delete();
        } catch (Throwable ignored) { }
    }
}
