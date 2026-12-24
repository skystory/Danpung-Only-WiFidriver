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
import java.util.List;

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
    // AA 깨우기 시간값
    static long aaServiceWaitMs = 60000, aaServiceSettleMs = 3000, aaRunningSettleMs = 500, aaPhoneWaitMs = 120000,
                aaGraceMissedMs = 500, aaGraceConnectedMs = 2000, aaGraceNewPhoneMs = 10000, aaWatchMs = 30000,
                aaNoReactionMs = 12000, aaSppWaitMs = 24000, aaBusyWaitMs = 60000, aaApBackWaitMs = 30000, aaPollMs = 500;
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
            else daemon.runDaemon();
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
    // 순정 전원 서비스(IMicomPowerService.getPowerStatus, 트랜잭션 1): 0 = ACC 켜짐, 255·7 = 꺼짐(단풍과 같은 판정). 모르면 -1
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
    // 시동(ACC) 꺼짐: 단풍 표시가 있으면 그것을, 없으면 순정 전원 서비스를 본다.
    // 단풍과 같이 0 = 켜짐, 255(OFF)·7(PRESYSTEMOFF) = 꺼짐, 그 밖(바뀌는 중·읽기 실패)은 이전 판정을 그대로 둔다
    static boolean accOffDecision;
    static boolean accKnown;                                        // 이번 판정이 실제 값에 근거했는가(아니면 이전 판정 유지)
    static String accSource = "";                                   // 판정 근거(로그용)
    static boolean accOff() {
        int power = micomPowerStatus();
        accKnown = true;
        if (power == 255 || power == 7) { accSource = "전원값 " + power; return accOffDecision = true; }
        if (power == 0) { accSource = "전원값 0"; return accOffDecision = false; }
        if (power < 0) {                                            // 전원 서비스를 못 읽을 때만 단풍 표시(같은 값을 옮겨 적은 것)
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
    static boolean projectionActive() {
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
                            for (int projectionPort : PROJECTION_PORTS) if (port == projectionPort) return true;
                        }
                    }
                } finally { reader.close(); }
            } catch (Exception unreadable) { }
        }
        return false;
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
            if (accOff()) { log("껐다 켜는 중 시동 꺼짐 — 켜지 않음"); stateSince = now(); return; }
            apEnable(true);
        }
        catch (Throwable failed) { log("껐다 켜기 실패: " + failed); }
        execLater("settings", "put", "global", "wifi_ap_on", "0");
        stateSince = now();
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
        try { apEnable(true); } catch (Throwable failed) { log("켜기 실패: " + failed); }
        execLater("settings", "put", "global", "wifi_ap_on", "0");
        stateSince = now();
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
        while (!(ourWlan() && halReady())) {
            if (!waitLogged) { log("동글 wlan0 과 순정 HAL 준비를 기다림"); waitLogged = true; }
            if (stopRequested()) return;
            if (!halGated && now() - gateCheckedAt >= 10000) { halGated = isGated(); gateCheckedAt = now(); }   // md5 는 10초에 한 번만
            sleep(500);
        }
        if (startSettleMs > 0) sleep(startSettleMs);
        boolean accLogged = false;
        accStopped = accOff();
        log("시동 상태: " + (accStopped ? "꺼짐" : "켜짐") + " (" + accSource + ")");
        while (accOff()) {                                             // 시동이 꺼진 채 켜진 경우(원격 등)는 켜질 때까지 기다림
            if (!accLogged) { log("시동 꺼짐 — 시동이 켜지면 핫스팟을 켬"); accLogged = true; }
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
                if (lastSleepGap >= 0 && sleepGap - lastSleepGap > 3000) { wakeAt = time; aaWakeCycleDone = false; log("절전에서 깨어남(잠든 시간 " + ((sleepGap - lastSleepGap) / 1000) + "초) — 핫스팟을 바로 확인"); }
                lastSleepGap = sleepGap;
            }
            boolean accNow = accOff();
            if (accNow != accStopped) {
                accStopped = accNow; accStoppedShared = accNow;
                if (accNow) { log("시동 꺼짐(" + accSource + ") — 핫스팟 끔(시동이 켜지면 바로 다시 켬)"); accOffHandledAt = -1; network(false); }
                else { wakeAt = time; aaWakeCycleDone = false; log("시동 켜짐(" + accSource + ") — 핫스팟을 바로 켬"); }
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
                lastState = state; stateSince = time; hostapdCheckedAt = -1;
                lastNetworkAt = -1;                                     // 켜지거나 꺼지면 경로 규칙을 바로 맞춘다
            }
            long held = time - stateSince;
            boolean wlan = ourWlan();
            if (lastNetworkAt < 0 || time - lastNetworkAt >= networkEveryMs) { network(state == AP_ENABLED); lastNetworkAt = time; }
            if (!wlan) return;                                          // 동글이 없으면 손대지 않는다
            if (!halGated && !halReady()) return;                       // 대역 bcmdhd 가 다시 올라올 때까지
            // 동글이 다시 잡혀 wlan0 이 새로 생겼는데(절전 복귀 등) 핫스팟은 예전 것으로 "켜짐"이면 바로 껐다 켠다
            String ifindex = readFirstLine("/sys/class/net/" + WLAN + "/ifindex");
            boolean wlanRenewed = lastIfindex.length() > 0 && ifindex.length() > 0 && !ifindex.equals(lastIfindex);
            if (ifindex.length() > 0) lastIfindex = ifindex;
            if (wlanRenewed && (state == AP_ENABLED || state == AP_ENABLING)) { restart("wlan0 이 새로 생김(동글 다시 잡힘)", true); return; }
            if (state == AP_ENABLING && held > enablingStuckMs) restart("켜는 중에 멈춤");
            else if (state == AP_ENABLED && held > noHostapdMs && !hostapdCached(time)) restart("hostapd 없음");
            else if (state == AP_ENABLED && held > noProjectionModeMs && mode == 0) restart("프로젝션 모드 아님(0)");
            else if (state == AP_ENABLED && held > idleNormalModeMs && mode == 1 && clientCount() == 0 && !projectionActive()) restart("일반 모드(1), 연결 기기 없음");
            else if (state == AP_FAILED && held > failedMs) restart("실패 상태");
            else if (state == AP_DISABLED && justWoke) { if (turnOn("깨어난 뒤 꺼져 있음", true)) wakeAt = -1; }
            else if (state == AP_DISABLING && held > enablingStuckMs) restart("끄는 중에 멈춤");
            else if (state == AP_DISABLED && held > disabledMs) turnOn("꺼진 상태 " + (held / 1000) + "초");
            // 핫스팟이 정말 준비됐는지(켜짐·프로젝션 모드·wlan0 주소) 한 번 기록 — 휴대폰 연결 시도와 시각을 비교하는 용도
            if (state == AP_ENABLED && mode == 2 && readySeenFor != stateSince
                    && (addressCheckedAt < 0 || time - addressCheckedAt >= 500) && (addressCheckedAt = time) > 0 && wlanHasAddress()) {
                readySeenFor = stateSince;
                log("핫스팟 준비 완료(켜짐·모드 2·wlan0 주소) — 이 시점 뒤에 휴대폰이 블루투스로 붙어야 AA 가 자동 연결됨");
            }
            // AA 깨우기: 준비 완료 상태면 시동 한 번에 1회(순정이 못 붙이면 대신 부탁). 진행 중·이미 함이면 아무것도 안 함
            if (state == AP_ENABLED && readySeenFor == stateSince) startAaWake("핫스팟 준비 완료");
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
    static final String AA_WAKE_DIR = "/data/local/tmp/Danpung-Only-WiFidriver";
    static final String AA_WAKE_OFF = AA_WAKE_DIR + "/aa-wake.off";              // 이 파일이 있으면 AA 깨우기를 하지 않음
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

    // AA 기록: 순정 AA 연결 단계가 찍히는 logcat 줄만 골라 핫스팟 로그에 옮긴다(폰 주소는 끝 두 자리만).
    // 폰 블루투스 연결 줄("Bluetooth Connection is successed to")로 연결된 폰 주소도 알아낸다
    static final String[] AA_LOG_TAGS = { "AAProjection:V", "PhoneProjection:V", "BTCMStateMachine:V", "GalReceiver:V", "GalReceiverService:V" };
    static final String[] AA_LOG_KEYS = {
        "Bluetooth Connection is successed", "Bluetooth is disconnected", "START_SPP_CONNECT_FOR_CONNECTIVITY", "onBTCMSppStatusChanged",
        "Sent WifiVersionRequest", "wirelessSupported = ", "getWiFiApMode", "return APMode.UNKNOWN", "isWifiApEnable = ",
        "requestWLDeviceReadyStatusUpdate", "PP Service is Running", "is not Ready Device", "isCheckReady ret = false",
        "Sent start request", "MSG_WIFI_TRANSPORT_INIT retu", "Connection status STATUS_", "WifiTransport", "retry Wireless connection",
        "ACTION_WIRELESS_SPP_CONNECT_TIMEOUT", "==> rfcommDisconnect", "onSppConnect", "Already AA", "connectivityConnectionTimeout",
        "canStartConnection = false", "getWirelessConnection = false", "connectPP" };
    static final java.util.regex.Pattern MAC_PATTERN = java.util.regex.Pattern.compile("([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}");
    static final java.util.regex.Pattern BT_CONNECTED = java.util.regex.Pattern.compile("Bluetooth Connection is successed to.*?(([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2})");
    static long aaLogMaxMs = 300000; static int aaLogMaxLines = 400;

    static final class AaLogWatcher extends Thread {
        volatile String btConnectedPhone = "";              // logcat 으로 본 마지막 블루투스 연결 폰(끊기면 "")
        volatile long btConnectedAt = -1;                   // 그 줄을 읽은 때(데몬 시계)
        // 읽은 순서 번호(시작할 때 버퍼의 지난 줄부터 시간 순으로 읽음)로 사건의 앞뒤를 본다
        volatile long seq, btConnectedSeq, readySentSeq, ppRunningSeq, startRequestSeq, notReadySeq;
        volatile long ppRunningAt = -1;                     // "PP Service is Running"(AA 앱이 폰 프로젝션 시작을 확인)을 읽은 때
        volatile long stopAt;
        volatile boolean running = true;
        private Process process;
        AaLogWatcher() { super("aa-log"); setDaemon(true); stopAt = now() + aaLogMaxMs; }
        void stopSoon(long delayMs) { stopAt = Math.min(stopAt, now() + delayMs); }
        public void run() {
            int written = 0; String lastMessage = "";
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
                    String key = null;
                    for (String candidate : AA_LOG_KEYS) if (line.indexOf(candidate) >= 0) { key = candidate; break; }
                    if (key == null) continue;
                    seq++;
                    java.util.regex.Matcher connected = BT_CONNECTED.matcher(line);
                    if (connected.find()) { btConnectedPhone = normalizeBtAddress(connected.group(1)); btConnectedAt = now(); btConnectedSeq = seq; }
                    else if (line.indexOf("Bluetooth is disconnected") >= 0) btConnectedPhone = "";
                    else if (line.indexOf("send requestWLDeviceReadyStatusUpdate") >= 0 && (line.trim().endsWith(" 1") || line.trim().endsWith("(1)"))) readySentSeq = seq;   // AA 앱이 "준비 1" 보냄
                    else if (line.indexOf("PP Service is Running") >= 0) { ppRunningSeq = seq; ppRunningAt = now(); }
                    else if (line.indexOf("Sent start request") >= 0) startRequestSeq = seq;                 // 폰에 Wi-Fi 연결 요청을 보냄
                    else if (line.indexOf("is not Ready Device") >= 0) notReadySeq = seq;
                    String message = cleanLogLine(line);
                    if (message.equals(lastMessage) || written >= aaLogMaxLines) continue;
                    lastMessage = message; written++;
                    log("[AA 기록] " + message);
                }
            } catch (Throwable unavailable) {
                log("AA 기록: logcat 을 읽지 못함 — " + rootCause(unavailable));
            } finally {
                running = false;
                if (process != null) process.destroy();
            }
        }
    }
    // "12-24 15:21:16.526 I/PhoneProjection( 1234): 글" → "15:21:16.526 PhoneProjection: 글", 폰 주소는 끝 두 자리만, 220자까지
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
        String result = masked.toString().trim();
        return result.length() > 220 ? result.substring(0, 220) + "…" : result;
    }

    // 지금 블루투스로 붙어 있는 기기 주소들
    static List<String> connectedBtDevices(SystemInterface projection, AaLogWatcher watcher) {
        List<String> devices = new ArrayList<String>();
        if (watcher != null && watcher.btConnectedPhone.length() > 0) devices.add(watcher.btConnectedPhone);
        for (String getter : BT_DEVICE_GETTERS) {
            String address = normalizeBtAddress(projection.text(getter));
            if (address.length() > 0 && !devices.contains(address)) devices.add(address);
        }
        return devices;
    }
    // 연결할 폰: AA 기록(자동 연결 켜짐) 중 블루투스에 붙은 것, 없으면 기록의 첫 폰(마지막 연결 폰).
    // 블루투스 확인은 필수가 아니다 — 폰이 아직 준비되지 않았으면 AA 앱(GPM)이 연결 요청을 그냥 무시한다.
    // 기록을 못 읽었으면(null) 블루투스 첫 기기(통화 프로필 우선), 그것도 없으면 null
    static String pickAaPhone(List<String> aaPhones, List<String> btDevices) {
        if (aaPhones == null) return btDevices.isEmpty() ? null : btDevices.get(0);
        for (String phone : aaPhones) if (btDevices.contains(phone)) return phone;
        return aaPhones.isEmpty() ? null : aaPhones.get(0);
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
        text.append(" / logcat 블루투스=").append(watcher != null && watcher.btConnectedPhone.length() > 0 ? maskBtAddress(watcher.btConnectedPhone) : "-");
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

    private void aaWakeFinish(String result, String logText) { aaWakeResult = result; log("AA 깨우기: " + logText); }

    // 계속해도 되는가(시동·삭제·핫스팟). 핫스팟이 잠깐 꺼졌으면 다시 켜질 때까지(최대 30초) 기다린다. 안 되면 이유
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
        try {
            projection.call("connectPP", new Class<?>[] { int.class, String.class, String.class, int.class }, PP_TYPE_AA, phone, null, 1);
            log("AA 깨우기: 순정 프로젝션에 AA 연결 요청(connectPP " + attempt + "회째, 폰 " + maskBtAddress(phone) + ")");
            return true;
        } catch (Throwable failed) { log("AA 깨우기: connectPP 호출 실패 — " + rootCause(failed)); return false; }
    }
    static String rootCause(Throwable failed) {
        while (failed.getCause() != null && failed.getCause() != failed) failed = failed.getCause();
        return failed.toString();
    }

    // 부팅 완료 때: AA 기록을 미리 켜고(놓친 "준비" 신호·폰 블루투스 연결을 앞서 봐 둠), 순정 AA 설정·폰 기록을 미리 읽는다
    void startAaPrefetch() {
        if (new File(root + AA_WAKE_OFF).exists()) return;
        AaLogWatcher watcher = new AaLogWatcher();
        aaWatcher = watcher; watcher.start();
        Thread prefetch = new Thread("aa-prefetch") { public void run() {
            try {
                aaSettingPrefetched = exec("settings", "get", "system", "androidauto_information").trim();
                aaPhonesPrefetched = loadAutoConnectAaPhones();
            } catch (Throwable ignored) { }
            finally { aaPrefetchDone = true; }
        } };
        prefetch.setDaemon(true); aaPrefetchThread = prefetch; prefetch.start();
    }

    // 핫스팟 준비 완료 때 감시 루프가 부른다(시동 한 번에 1회, 따로 스레드)
    void startAaWake(String why) {
        if (aaWakeCycleDone || aaWakeRunning) return;
        aaWakeCycleDone = true;
        if (new File(root + AA_WAKE_OFF).exists()) { aaWakeResult = "끔"; log("AA 깨우기: 꺼 둠(" + AA_WAKE_OFF + ") — 하지 않음"); return; }
        aaWakeRunning = true;
        final String reason = why;
        Thread worker = new Thread("aa-wake") { public void run() {
            try { aaWakeSequence(reason, false); }
            catch (Throwable unexpected) { aaWakeFinish("오류", "오류로 멈춤 — " + rootCause(unexpected)); }
            finally { aaWakeRunning = false; }
        } };
        worker.setDaemon(true); worker.start();
    }

    // AA 깨우기 순서. manual: 시동 확인·순정 유예 없이 바로(시험용 aa-wake 모드)
    //   콜드 부팅 때 폰은 폰 프로젝션 앱보다 먼저 블루투스로 무선 준비를 마치고, AA 앱(GPM)이 보낸 "준비" 신호를
    //   아직 뜨지 않은 폰 프로젝션이 놓친다(순정은 다시 보내지 않음). 폰 프로젝션이 그 신호를 받았다면
    //   할 일(PPManager.connectPP(2, 폰 주소))을 우리가 대신 부른다.
    void aaWakeSequence(String why, boolean manual) {
        aaWakeResult = "진행 중";
        log("AA 깨우기: 시작(" + why + ")");
        AaLogWatcher watcher = aaWatcher;                             // 부팅 때 켠 기록이 살아 있으면 그대로(놓친 신호까지 봐 둠)
        if (watcher == null || !watcher.running) { watcher = new AaLogWatcher(); aaWatcher = watcher; watcher.start(); }
        try { aaWakeSteps(manual, watcher); }
        finally { watcher.stopSoon(60000); }                          // 결과 뒤 1분 더 기록하고 멈춤
    }

    private void aaWakeSteps(boolean manual, AaLogWatcher watcher) {
        // 1) 순정 프로젝션 서비스와 AA 수신기(GPM)가 떠서 자리 잡을 때까지
        long waitStart = now(), readySince = -1;
        SystemInterface projection = null;
        while (true) {
            if (stopRequested()) { aaWakeFinish("그만둠", "패키지 삭제 진행 — 그만둠"); return; }
            projection = SystemInterface.get(PP_SERVICE, PP_INTERFACE);
            boolean processesUp = processRunning(PP_PROCESS) && processRunning(GPM_PROCESS);
            if (projection != null && processesUp) { if (readySince < 0) readySince = now(); }
            else readySince = -1;
            if (projection != null && watcher.ppRunningAt >= 0 && now() - watcher.ppRunningAt >= aaRunningSettleMs) {
                log("AA 깨우기: 폰 프로젝션 시작 확인(PP Service is Running)"); break;
            }
            if (readySince >= 0 && (manual || now() - readySince >= aaServiceSettleMs)) break;
            if (now() - waitStart >= aaServiceWaitMs) {
                if (projection != null) { log("AA 깨우기: AA 수신기 프로세스를 확인하지 못함 — 서비스만 보고 진행"); break; }
                aaWakeFinish("서비스 없음", "순정 프로젝션 서비스(" + PP_SERVICE + ")를 찾지 못해 그만둠"); return;
            }
            sleep(aaPollMs);
        }
        if (aaSessionActive(projection)) { aaWakeFinish("이미 연결됨", "AA 가 이미 연결됨 — 할 일 없음"); return; }
        // 2) 순정 AA 설정
        Thread prefetch = aaPrefetchThread;
        if (prefetch != null && !aaPrefetchDone) { try { prefetch.join(5000); } catch (InterruptedException ignored) { } }
        boolean usePrefetch = aaPrefetchDone && prefetch != null && !manual;
        aaPrefetchThread = null;                                      // 미리 읽은 값은 부팅 첫 회만(다음 시동엔 새로 읽음)
        String aaSetting = usePrefetch && aaSettingPrefetched != null ? aaSettingPrefetched
                : exec("settings", "get", "system", "androidauto_information").trim();
        if ("0".equals(aaSetting)) { aaWakeFinish("AA 설정 꺼짐", "순정 설정에서 Android Auto 가 꺼져 있어 하지 않음"); return; }
        // 3) 연결할 폰: 순정 기록에서 자동 연결이 켜진 AA 폰(블루투스에 붙은 것 우선, 없으면 마지막 연결 폰)
        List<String> aaPhones = usePrefetch && aaPhonesPrefetched != null ? aaPhonesPrefetched : loadAutoConnectAaPhones();
        if (aaPhones == null) log("AA 깨우기: 순정 폰 기록을 읽지 못함 — 블루투스로 붙은 폰으로 시도");
        else if (aaPhones.isEmpty()) { aaWakeFinish("대상 없음", "자동 연결이 켜진 AA 폰 기록이 없어 하지 않음"); return; }
        List<String> btDevices = connectedBtDevices(projection, watcher);
        String phone = pickAaPhone(aaPhones, btDevices);
        log("AA 깨우기: " + aaDiagnostics(projection, watcher, phone));
        if (phone == null) {                                          // 기록을 못 읽은 경우만: 블루투스로 붙는 폰을 기다림
            log("AA 깨우기: 폰이 블루투스로 붙기를 기다림(최대 " + (aaPhoneWaitMs / 1000) + "초)");
            long phoneWaitStart = now();
            while ((phone = pickAaPhone(aaPhones, connectedBtDevices(projection, watcher))) == null) {
                if (aaSessionActive(projection)) { aaWakeFinish("연결됨(순정)", "순정이 스스로 AA 를 연결함"); return; }
                String blocker = aaWakeBlocker(manual);
                if (blocker != null) { aaWakeFinish("그만둠", blocker + " — 그만둠"); return; }
                if (now() - phoneWaitStart >= aaPhoneWaitMs) { aaWakeFinish("폰 없음", "블루투스로 붙은 폰이 없어 그만둠"); return; }
                sleep(aaPollMs);
            }
        }
        boolean onBluetooth = connectedBtDevices(projection, watcher).contains(phone);
        // 놓친 신호: AA 앱이 "준비 1"을 폰 프로젝션 시작 전에 보냄 → 순정은 스스로 연결하지 않으니 바로(0.5초)
        boolean missedReady = watcher.readySentSeq > 0 && watcher.ppRunningSeq > watcher.readySentSeq;
        // 폰 프로젝션이 뜬 뒤에 블루투스로 붙은 폰: 순정이 신호를 받아 지금 스스로 연결하는 중일 수 있어 더 기다린다
        // (줄의 순서로 본다. 기록을 켤 때 버퍼의 지난 줄을 한꺼번에 읽으므로 읽은 시각으로는 판단하지 않음)
        boolean justConnected = watcher.btConnectedSeq > 0 && phone.equals(watcher.btConnectedPhone) && watcher.btConnectedSeq > watcher.ppRunningSeq;
        long graceMs = manual ? 0 : (missedReady && !justConnected ? aaGraceMissedMs : (justConnected ? aaGraceNewPhoneMs : aaGraceConnectedMs));
        log("AA 깨우기: 폰 " + maskBtAddress(phone) + (onBluetooth ? " 블루투스 연결 확인" : " (블루투스 연결은 확인 못 함 — 마지막 연결 폰으로 시도)")
                + (missedReady ? ", 폰 프로젝션이 AA 앱의 준비 신호를 놓침" : "") + (justConnected ? ", 방금 블루투스로 붙음" : "")
                + " — " + String.format("%.1f", graceMs / 1000.0) + "초 동안 순정이 스스로 연결하는지 지켜봄");
        if (graceMs > 0 && aaWaitSession(projection, graceMs)) { aaWakeFinish("연결됨(순정)", "순정이 스스로 AA 를 연결함"); return; }
        // 4) 통화·후진 중이면 끝날 때까지(최대 60초)
        SystemInterface mode = SystemInterface.get(MODE_SERVICE, MODE_INTERFACE);
        long busyStart = now(); String busy;
        boolean busyLogged = false;
        while ((busy = aaBusyReason(projection, mode)) != null) {
            if (!busyLogged) { log("AA 깨우기: " + busy + " — 끝나면 시도(최대 " + (aaBusyWaitMs / 1000) + "초)"); busyLogged = true; }
            if (now() - busyStart >= aaBusyWaitMs) { aaWakeFinish("그만둠", busy + "이 계속되어 그만둠"); return; }
            sleep(aaPollMs);
        }
        // 5) connectPP 1회 → 30초 지켜봄
        String blocker = aaWakeBlocker(manual);
        if (blocker != null) { aaWakeFinish("그만둠", blocker + " — 그만둠"); return; }
        if (aaSessionActive(projection)) { aaWakeFinish("연결됨(순정)", "순정이 스스로 AA 를 연결함"); return; }
        long seqBeforeCall = watcher.seq;
        if (!aaConnectPP(projection, phone, 1)) { aaWakeFinish("호출 실패", "순정 프로젝션 호출이 안 돼 그만둠"); return; }
        if (aaWatchAfterConnect(projection, watcher, seqBeforeCall)) { aaWakeFinish("연결됨", "AA 연결됨(connectPP 1회째)"); return; }
        log("AA 깨우기: " + aaDiagnostics(projection, watcher, phone));
        // 6) 폰과의 AA 블루투스 채널이 끊겼을 수 있다 → SPP(블루투스 채널) 다시 요청 1회, 준비되면 connectPP 1회 더
        blocker = aaWakeBlocker(manual);
        if (blocker != null) { aaWakeFinish("그만둠", blocker + " — 그만둠"); return; }
        try {
            projection.call("requestConnectSPP", new Class<?>[] { String.class }, phone);
            log("AA 깨우기: 연결되지 않음 — 폰과의 블루투스 채널(SPP) 다시 요청");
        } catch (Throwable failed) { log("AA 깨우기: requestConnectSPP 호출 실패 — " + rootCause(failed)); }
        long sppStart = now();
        while (now() - sppStart < aaSppWaitMs) {
            if (aaSessionActive(projection)) { aaWakeFinish("연결됨", "AA 연결됨(블루투스 채널 다시 요청 뒤)"); return; }
            try {
                Object ready = projection.call("isWLDeviceReadyState", new Class<?>[] { String.class, String.class }, phone, null);
                if (Boolean.TRUE.equals(ready) && now() - sppStart >= 2000) { log("AA 깨우기: 폰 무선 연결 준비됨"); break; }
            } catch (Throwable unknown) { }
            sleep(aaPollMs);
        }
        if (aaWaitSession(projection, manual ? 0 : 5000)) { aaWakeFinish("연결됨", "AA 연결됨(블루투스 채널 다시 요청 뒤)"); return; }
        blocker = aaWakeBlocker(manual);
        if (blocker != null) { aaWakeFinish("그만둠", blocker + " — 그만둠"); return; }
        if (aaBusyReason(projection, mode) != null) { aaWakeFinish("그만둠", "통화·후진 중이라 마지막 시도를 하지 않음"); return; }
        long seqBeforeSecond = watcher.seq;
        if (aaConnectPP(projection, phone, 2) && aaWatchAfterConnect(projection, watcher, seqBeforeSecond)) { aaWakeFinish("연결됨", "AA 연결됨(connectPP 2회째)"); return; }
        log("AA 깨우기: " + aaDiagnostics(projection, watcher, phone));
        aaWakeFinish("연결 안 됨", "연결되지 않음 — 이번 시동에는 더 시도하지 않음(휴대폰에서 AA 를 다시 열거나 블루투스를 다시 연결해 보세요)");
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
