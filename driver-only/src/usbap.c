/*
 * usbap — USBdongle-Native-WiFidriver 의 작은 도우미 (정적 ARM, Android 4.4 toolbox 에 없는 기능만)
 *
 *   usbap softap-check <softap.conf>
 *       순정 핫스팟 설정(softap.conf, 바이너리)을 읽어 형식만 보고한다. 값은 출력하지 않는다.
 *       출력: "ok ver=<n> ssid_len=<n> psk_len=<n>" 또는 "err <이유>"
 *   usbap hostapd-conf <softap.conf> <out.conf> <iface> <channel> <hw_mode> <ht_capab|-> <ctrl_dir>
 *       softap.conf 의 SSID·비밀번호로 hostapd 설정을 쓴다(wifi:wifi 0600). 비밀번호는 셸·명령줄·로그를 거치지 않는다.
 *       단풍(Danpung) 외부 AP 검사 조건: 소유자 root/wifi(1010), 그룹·기타 쓰기 권한 없음, 키 중복 없음, channel= 필수,
 *       ssid 1~32 바이트·제어문자 없음(\ 와 " 는 단풍이 거부), wpa_passphrase 8~63 출력 가능 ASCII.
 *       출력: "ok" 또는 "err <이유>"
 *   usbap mkfifo <path>
 *       0600 FIFO 를 새로 만든다(있던 것은 지운다). dnsmasq 표준입력용.
 *
 * softap.conf 해석은 Korea Projection(hotspot.sh parse_conf)과 같은 규칙이다:
 *   앞의 4바이트 = 형식 버전(int, big-endian). 그 뒤에서 "2바이트 big-endian 길이(1~63) + 그 길이만큼의 글자" 꼴을
 *   차례로 찾는다. 1·3번째 문자열은 UTF-8 을 허용하고 2·4번째는 출력 가능한 ASCII(0x20~0x7e)만 허용한다.
 *   2번째 = SSID, 4번째 = 비밀번호 (Gen5W 국내형 순정 형식).
 *
 * SPDX-License-Identifier: GPL-2.0-only
 */
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#define SOFTAP_MAX_BYTES 4096
#define MAX_STRINGS 8

struct softap_values {
    unsigned version;
    int count;
    char text[MAX_STRINGS][64];
    int length[MAX_STRINGS];
};

static int read_file(const char *path, unsigned char *buffer, int capacity) {
    int fd = open(path, O_RDONLY);
    int total = 0;
    if (fd < 0) return -1;
    for (;;) {
        ssize_t got = read(fd, buffer + total, (size_t)(capacity - total));
        if (got < 0) { if (errno == EINTR) continue; close(fd); return -1; }
        if (got == 0) break;
        total += (int)got;
        if (total >= capacity) { close(fd); return -2; }   /* 너무 큼 */
    }
    close(fd);
    return total;
}

/* 길이 len 의 문자열이 허용 꼴인가: allow_utf8 이면 UTF-8 다중 바이트도 허용 */
static int string_ok(const unsigned char *s, int len, int allow_utf8) {
    int i = 0;
    while (i < len) {
        unsigned char c = s[i];
        if (c >= 32 && c <= 126) { i++; continue; }
        if (allow_utf8 && c >= 194 && c <= 244) {
            int follow = c <= 223 ? 1 : (c <= 239 ? 2 : 3), k;
            if (i + follow >= len) return 0;
            for (k = 1; k <= follow; k++) if (s[i + k] < 128 || s[i + k] > 191) return 0;
            i += 1 + follow;
            continue;
        }
        return 0;
    }
    return 1;
}

static int parse_softap(const char *path, struct softap_values *out, const char **why) {
    unsigned char data[SOFTAP_MAX_BYTES];
    int size = read_file(path, data, sizeof(data)), i;
    memset(out, 0, sizeof(*out));
    if (size == -1) { *why = "read"; return -1; }
    if (size == -2) { *why = "toobig"; return -1; }
    if (size < 4) { *why = "short"; return -1; }
    out->version = ((unsigned)data[0] << 24) | ((unsigned)data[1] << 16) | ((unsigned)data[2] << 8) | data[3];
    i = 0;
    while (i + 2 < size && out->count < MAX_STRINGS) {
        int len = data[i] * 256 + data[i + 1];
        if (len >= 1 && len <= 63 && i + 2 + len <= size) {
            int allow_utf8 = (out->count == 0 || out->count == 2);   /* 1·3번째 */
            if (string_ok(data + i + 2, len, allow_utf8)) {
                memcpy(out->text[out->count], data + i + 2, (size_t)len);
                out->text[out->count][len] = 0;
                out->length[out->count] = len;
                out->count++;
                i += 2 + len;
                continue;
            }
        }
        i++;
    }
    if (out->count < 4) { *why = "fewstrings"; return -1; }
    if (out->length[1] < 1 || out->length[1] > 32) { *why = "ssidlen"; return -1; }
    if (strchr(out->text[1], '\\') || strchr(out->text[1], '"')) { *why = "ssidchar"; return -1; }   /* 단풍이 거부하는 글자 */
    if (out->length[3] < 8 || out->length[3] > 63) { *why = "psklen"; return -1; }
    return 0;
}

static int arg_ok(const char *s) {   /* 설정 파일에 넣을 인자: 줄바꿈·제어문자 금지 */
    for (; *s; s++) if ((unsigned char)*s < 32 || *s == 127) return 0;
    return 1;
}

static int write_hostapd_conf(int argc, char **argv) {
    const char *softap = argv[2], *out_path = argv[3], *iface = argv[4], *channel = argv[5];
    const char *hw_mode = argv[6], *ht_capab = argv[7], *ctrl_dir = argv[8], *why = "";
    struct softap_values values;
    char tmp_path[512];
    FILE *conf;
    int fd, i;
    (void)argc;
    for (i = 3; i <= 8; i++) if (!arg_ok(argv[i])) { puts("err badarg"); return 2; }
    if (parse_softap(softap, &values, &why) != 0) { printf("err %s\n", why); return 1; }
    if (snprintf(tmp_path, sizeof(tmp_path), "%s.tmp", out_path) >= (int)sizeof(tmp_path)) { puts("err path"); return 2; }
    unlink(tmp_path);
    fd = open(tmp_path, O_WRONLY | O_CREAT | O_EXCL, 0600);
    if (fd < 0) { puts("err create"); return 1; }
    conf = fdopen(fd, "w");
    if (!conf) { close(fd); unlink(tmp_path); puts("err create"); return 1; }
    fprintf(conf, "interface=%s\n", iface);
    fprintf(conf, "driver=nl80211\n");
    fprintf(conf, "ctrl_interface=%s\n", ctrl_dir);
    fprintf(conf, "ssid=%s\n", values.text[1]);
    fprintf(conf, "channel=%s\n", channel);
    fprintf(conf, "hw_mode=%s\n", hw_mode);
    if (strcmp(ht_capab, "-") != 0) fprintf(conf, "ht_capab=%s\n", ht_capab);
    fprintf(conf, "ieee80211n=1\n");
    fprintf(conf, "max_num_sta=5\n");
    fprintf(conf, "ignore_broadcast_ssid=0\n");
    fprintf(conf, "wpa=2\n");
    fprintf(conf, "wpa_key_mgmt=WPA-PSK\n");
    fprintf(conf, "rsn_pairwise=CCMP\n");
    fprintf(conf, "wpa_passphrase=%s\n", values.text[3]);
    if (fflush(conf) != 0 || fsync(fd) != 0) { fclose(conf); unlink(tmp_path); puts("err write"); return 1; }
    fclose(conf);
    /* 단풍 조건: 소유자 uid 0 또는 1010, (mode & 022) == 0. hostapd 가 wifi(1010)로 내려가도 읽을 수 있게 wifi:wifi 0600 */
    if (chown(tmp_path, 1010, 1010) != 0) { /* root 가 아니면 실패해도 진행(시험 환경) */ }
    chmod(tmp_path, 0600);
    if (rename(tmp_path, out_path) != 0) { unlink(tmp_path); puts("err rename"); return 1; }
    memset(&values, 0, sizeof(values));
    puts("ok");
    return 0;
}

int main(int argc, char **argv) {
    if (argc >= 3 && strcmp(argv[1], "softap-check") == 0) {
        struct softap_values values;
        const char *why = "";
        if (parse_softap(argv[2], &values, &why) != 0) { printf("err %s ver=%u strings=%d\n", why, values.version, values.count); return 1; }
        printf("ok ver=%u ssid_len=%d psk_len=%d\n", values.version, values.length[1], values.length[3]);
        memset(&values, 0, sizeof(values));
        return 0;
    }
    if (argc == 9 && strcmp(argv[1], "hostapd-conf") == 0) return write_hostapd_conf(argc, argv);
    if (argc == 3 && strcmp(argv[1], "mkfifo") == 0) {
        unlink(argv[2]);
        if (mkfifo(argv[2], 0600) != 0) { printf("err %s\n", strerror(errno)); return 1; }
        puts("ok");
        return 0;
    }
    fprintf(stderr, "usage: usbap softap-check <file> | hostapd-conf <softap> <out> <iface> <ch> <hw> <ht|-> <ctrl> | mkfifo <path>\n");
    return 2;
}
