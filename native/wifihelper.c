#define _FILE_OFFSET_BITS 64
/*
 * wifihelper — 단풍전용와이파이드라이버(Danpung-Only-WiFidriver) 진단 도우미 (정적 ARM)
 *
 *   wifihelper ksym <심볼>
 *       /proc/kallsyms 에 그 심볼이 있으면 "yes"(0), 없으면 "no"(1), 못 읽으면 "err"(2).
 *       커널 맞춤 선택: __stack_chk_fail 이 있으면 스택 보호 커널용, 없으면 스택 보호 없는 커널용 드라이버를 쓴다.
 *
 *   wifihelper panicscan <파일>...
 *       직전 부팅의 커널 기록(/proc/last_kmsg, pstore console-ramoops 등)에서 패닉·Oops 를 찾고,
 *       "PC is at … [모듈]" / "LR is at … [모듈]" 줄로 원인 모듈을 본다.
 *       출력: none | panic other | panic 8851bu | panic 88x2bu
 *
 *   wifihelper eject <버스> <장치번호>
 *       Realtek 동글이 드라이버 CD 모드(0bda:1a2b / 0bda:1a2c)로 잡혔을 때 SCSI "꺼내기"를 보내 Wi-Fi 모드로 바꾼다.
 *       usbfs 노드는 직접 만들어 연다(AOA 가드가 그 자리를 빈 폴더로 막아 두기 때문). 커널 usb-storage 를 떼고
 *       인터페이스 0 을 잡은 뒤 PREVENT/ALLOW MEDIUM REMOVAL(허용) → START STOP UNIT(꺼내기) 를 보낸다.
 *
 *   wifihelper halscan <파일>
 *       순정 Wi-Fi HAL 라이브러리(libhardware_legacy.so 등)에서 드라이버 적재와 관련된 문자열만 뽑아 보여 준다.
 *       (드라이버 모듈 경로·이름, wlan.driver.status 속성, firmware_path 파라미터 경로 등)
 *       툴박스에 strings/grep 이 없어 상태 리포트에서 이 도우미로 확인한다. 파일은 읽기만 한다.
 */
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <unistd.h>
#include <linux/usbdevice_fs.h>
#include <linux/usb/ch9.h>
#include "xz.h"

#define MAX_FOUND   48
#define MIN_LEN     4
#define MAX_LEN     200

static const char *interesting_words[] = {
    "bcmdhd", ".ko", "wlan.driver", "firmware_path", "nvram_path", "/sys/module",
    "/system/wifi", "/system/lib/modules", "/vendor/", "fw_", "insmod", "rmmod", "wifi.interface", "hostapd", "iface_name", "wlan.driver", 0
};

static char found_list[MAX_FOUND][MAX_LEN + 1];
static int  found_count;

static int is_interesting(const char *text)
{
    int word_index;
    for (word_index = 0; interesting_words[word_index]; word_index++)
        if (strstr(text, interesting_words[word_index])) return 1;
    return 0;
}

static void remember(const char *text)
{
    int seen_index;
    if (found_count >= MAX_FOUND || !is_interesting(text)) return;
    for (seen_index = 0; seen_index < found_count; seen_index++)
        if (strcmp(found_list[seen_index], text) == 0) return;
    strncpy(found_list[found_count], text, MAX_LEN);
    found_list[found_count][MAX_LEN] = 0;
    puts(found_list[found_count]);
    found_count++;
}

static int halscan(const char *path)
{
    FILE *library_file = fopen(path, "rb");
    char current_text[MAX_LEN + 1];
    int text_length = 0, byte_value;

    if (!library_file) { printf("err open %s\n", path); return 1; }
    while ((byte_value = fgetc(library_file)) != EOF) {
        if (byte_value >= 0x20 && byte_value < 0x7f) {
            if (text_length < MAX_LEN) current_text[text_length++] = (char)byte_value;
            continue;
        }
        if (text_length >= MIN_LEN) { current_text[text_length] = 0; remember(current_text); }
        text_length = 0;
    }
    if (text_length >= MIN_LEN) { current_text[text_length] = 0; remember(current_text); }
    fclose(library_file);
    if (found_count == 0) puts("(관련 문자열 없음)");
    return 0;
}

/* ---------------------------------------------------------------- ksym */
static int ksym(const char *symbol_name)
{
    FILE *symbol_file = fopen("/proc/kallsyms", "r");
    char line[512];
    size_t name_length = strlen(symbol_name);
    if (!symbol_file) { puts("err"); return 2; }
    while (fgets(line, sizeof(line), symbol_file)) {
        /* "주소 타입 이름[\t[모듈]]" */
        char *name_start = strchr(line, ' ');
        if (!name_start || !(name_start = strchr(name_start + 1, ' '))) continue;
        name_start++;
        if (strncmp(name_start, symbol_name, name_length) == 0 &&
            (name_start[name_length] == '\n' || name_start[name_length] == 0)) {      /* 모듈 심볼("\t[모듈]")은 제외: 커널 판별용 */
            fclose(symbol_file); puts("yes"); return 0;
        }
    }
    fclose(symbol_file);
    puts("no");
    return 1;
}

/* ---------------------------------------------------------------- panicscan */
/* 패키지의 동글 드라이버 모듈 이름 — "PC is at 함수+0x.. [모듈]" 의 [모듈] 과 맞춘다 */
static const char *const known_modules[] = { "8851bu", "88x2bu", "8852bu", "8852au", "8852cu", "8812au", "8814au", "8821au", "8821cu" };
static const char *known_module_in(const char *line)
{
    size_t module_index;
    char bracketed[24];
    for (module_index = 0; module_index < sizeof(known_modules) / sizeof(known_modules[0]); module_index++) {
        snprintf(bracketed, sizeof(bracketed), "[%s]", known_modules[module_index]);
        if (strstr(line, bracketed)) return known_modules[module_index];
    }
    return NULL;
}

static int panicscan(int file_count, char **file_paths)
{
    /* 재부팅을 일으킨 패닉만 본다: "Kernel panic" 줄이 있어야 하고, 탓할 모듈은 그 줄 바로 앞 Oops 블록의
     * "PC is at / LR is at ... [모듈]" 로 정한다(앞서 지나간 죽지 않은 경고·Oops 는 세지 않음). */
    int file_index, readable_count = 0;
    const char *blamed_module = NULL;    /* 확정: 첫 "Kernel panic" 직전 블록의 모듈 */
    const char *block_module = NULL;     /* 지금 읽는 Oops 블록에서 본 모듈 */
    int panic_seen = 0;
    char line[1024];
    for (file_index = 0; file_index < file_count && !panic_seen; file_index++) {
        FILE *log_file = fopen(file_paths[file_index], "r");
        if (!log_file) continue;
        readable_count++;
        block_module = NULL;
        while (fgets(line, sizeof(line), log_file)) {
            if (strstr(line, "Internal error:") || strstr(line, "Unable to handle kernel")) block_module = NULL;   /* 새 Oops 블록 */
            if (strstr(line, "PC is at") || strstr(line, "LR is at")) {
                const char *module_name = known_module_in(line);
                if (module_name) block_module = module_name;
            }
            if (strstr(line, "Kernel panic")) { panic_seen = 1; blamed_module = block_module; break; }
        }
        fclose(log_file);
    }
    if (!readable_count) { puts("nolog"); return 0; }          /* 읽을 커널 기록이 없음(깨끗함과 구분) */
    if (!panic_seen) { puts("none"); return 0; }
    printf("panic %s\n", blamed_module ? blamed_module : "other");
    return 0;
}

/* ---------------------------------------------------------------- tail */
/* 파일의 마지막 max_bytes 바이트를 줄 경계부터 출력(상태 화면 앱의 로그 보기용, 4.4 toolbox 에는 tail 이 없음).
 * 출력 총량도 max_bytes 로 제한(읽는 동안 파일이 커져도). 창 안에 줄바꿈이 없으면 자른 자리부터 그대로 낸다. */
static int tail_file(const char *file_path, long max_bytes)
{
    FILE *log_file = fopen(file_path, "r");
    char buffer[4096];
    size_t read_count;
    off_t file_size, start_offset = 0;
    long written_total = 0;
    if (!log_file) { printf("(%s 없음)\n", file_path); return 1; }
    if (max_bytes < 1024) max_bytes = 1024;
    if (max_bytes > 262144) max_bytes = 262144;
    if (fseeko(log_file, 0, SEEK_END) != 0 || (file_size = ftello(log_file)) < 0) {
        printf("(%s 크기를 알 수 없음)\n", file_path); fclose(log_file); return 1;
    }
    if (file_size > max_bytes) {
        int previous_char;
        start_offset = file_size - max_bytes;
        /* 자른 자리 바로 앞이 줄바꿈이면 온전한 줄의 시작이므로 버리지 않는다 */
        fseeko(log_file, start_offset - 1, SEEK_SET);
        previous_char = fgetc(log_file);
        if (previous_char != '\n') {
            int skipped_char;
            off_t line_start = -1;
            while ((skipped_char = fgetc(log_file)) != EOF) if (skipped_char == '\n') { line_start = ftello(log_file); break; }
            if (line_start > 0) start_offset = line_start;            /* 줄바꿈이 없으면 자른 자리부터 */
        }
    }
    fseeko(log_file, start_offset, SEEK_SET);
    while (written_total < max_bytes && (read_count = fread(buffer, 1, sizeof(buffer), log_file)) > 0) {
        if ((long)read_count > max_bytes - written_total) read_count = (size_t)(max_bytes - written_total);
        fwrite(buffer, 1, read_count, stdout);
        written_total += (long)read_count;
    }
    fclose(log_file);
    return 0;
}

/* ---------------------------------------------------------------- eject */
static int bulk_transfer(int usb_fd, unsigned endpoint, void *data, unsigned length, unsigned timeout_ms)
{
    struct usbdevfs_bulktransfer transfer;
    transfer.ep = endpoint; transfer.len = length; transfer.timeout = timeout_ms; transfer.data = data;
    return ioctl(usb_fd, USBDEVFS_BULK, &transfer);
}

static int send_scsi(int usb_fd, unsigned endpoint_out, unsigned endpoint_in, unsigned tag,
                     const unsigned char *command, unsigned command_length)
{
    unsigned char command_block[31], status_block[13];
    int sent_length, received_length;
    memset(command_block, 0, sizeof(command_block));
    memcpy(command_block, "USBC", 4);
    command_block[4] = tag & 0xff; command_block[5] = (tag >> 8) & 0xff;
    command_block[6] = (tag >> 16) & 0xff; command_block[7] = (tag >> 24) & 0xff;
    /* 데이터 길이 0, 방향 0, LUN 0 */
    command_block[14] = command_length;
    memcpy(command_block + 15, command, command_length);
    sent_length = bulk_transfer(usb_fd, endpoint_out, command_block, sizeof(command_block), 3000);
    if (sent_length < 0 && errno == EPIPE) {                      /* 엔드포인트 정지(STALL) → 풀고 한 번 더 */
        ioctl(usb_fd, USBDEVFS_CLEAR_HALT, &endpoint_out);
        sent_length = bulk_transfer(usb_fd, endpoint_out, command_block, sizeof(command_block), 3000);
    }
    if (sent_length != (int)sizeof(command_block)) return -1;
    /* 상태 블록(CSW)은 장치가 이미 모드를 바꿨으면 오지 않을 수 있다: 받으면 "USBS"·상태를 돌려준다 */
    memset(status_block, 0, sizeof(status_block));
    received_length = bulk_transfer(usb_fd, endpoint_in, status_block, sizeof(status_block), 3000);
    if (received_length < 0 && errno == EPIPE) {
        ioctl(usb_fd, USBDEVFS_CLEAR_HALT, &endpoint_in);
        received_length = bulk_transfer(usb_fd, endpoint_in, status_block, sizeof(status_block), 3000);
    }
    if (received_length == (int)sizeof(status_block) && memcmp(status_block, "USBS", 4) == 0) return status_block[12];
    return 0x100;                                                 /* 상태 블록 없음(모드 전환으로 끊김 등) */
}

static int eject_device(unsigned bus_number, unsigned device_number)
{
    const char *node_path = "/dev/.danpungwifi-usbnode";
    unsigned char descriptors[1024];
    unsigned endpoint_in = 0, endpoint_out = 0;
    int usb_fd, read_length, offset, interface_zero = 0, storage_class = 0, eject_status;
    unsigned vendor_id, product_id;
    unsigned minor_number = (bus_number - 1) * 128 + (device_number - 1);
    struct usbdevfs_ioctl driver_command;
    unsigned interface_number = 0;
    static const unsigned char allow_removal[6] = { 0x1e, 0, 0, 0, 0, 0 };
    static const unsigned char eject_medium[6]  = { 0x1b, 0, 0, 0, 0x02, 0 };

    if (bus_number < 1 || bus_number > 64 || device_number < 1 || device_number > 127) {
        printf("ERR 0 bad bus/device %u-%u\n", bus_number, device_number); return 1;
    }
    unlink(node_path);
    if (mknod(node_path, S_IFCHR | 0600, makedev(189, minor_number)) != 0) {
        printf("ERR %d mknod %03u-%03u\n", errno, bus_number, device_number); return 1;
    }
    usb_fd = open(node_path, O_RDWR);
    unlink(node_path);
    if (usb_fd < 0) { printf("ERR %d open %03u-%03u\n", errno, bus_number, device_number); return 1; }

    /* 장치 + 구성 디스크립터: 인터페이스 0 의 벌크 IN/OUT 엔드포인트 찾기 */
    read_length = read(usb_fd, descriptors, sizeof(descriptors));
    /* 연 장치가 정말 CD 모드 Realtek 동글(0bda:1a2b/1a2c)인지 확인(그 사이 재열거로 다른 장치가 같은 번호를 받았을 수 있음) */
    if (read_length < 18 || descriptors[1] != USB_DT_DEVICE) {
        printf("ERR %d %03u-%03u: cannot read device descriptor\n", read_length < 0 ? errno : 0, bus_number, device_number); close(usb_fd); return 1;
    }
    vendor_id = descriptors[8] | (descriptors[9] << 8); product_id = descriptors[10] | (descriptors[11] << 8);
    if (vendor_id != 0x0bda || (product_id != 0x1a2b && product_id != 0x1a2c)) {
        printf("ERR 0 %03u-%03u: %04x:%04x is not a Realtek CD-mode dongle\n", bus_number, device_number, vendor_id, product_id); close(usb_fd); return 1;
    }
    for (offset = 0; offset + 2 <= read_length && descriptors[offset] >= 2; offset += descriptors[offset]) {
        unsigned char descriptor_type = descriptors[offset + 1];
        if (descriptor_type == USB_DT_INTERFACE && offset + 9 <= read_length) {
            interface_zero = descriptors[offset + 2] == 0;
            if (interface_zero) storage_class = descriptors[offset + 5] == 0x08;   /* mass storage */
        }
        if (descriptor_type == USB_DT_ENDPOINT && interface_zero && offset + 7 <= read_length &&
            (descriptors[offset + 3] & 0x03) == USB_ENDPOINT_XFER_BULK) {
            unsigned address = descriptors[offset + 2];
            if (address & 0x80) { if (!endpoint_in) endpoint_in = address; }
            else if (!endpoint_out) endpoint_out = address;
        }
    }
    if (!storage_class) { printf("ERR 0 %03u-%03u: interface 0 is not mass storage\n", bus_number, device_number); close(usb_fd); return 1; }
    if (!endpoint_in || !endpoint_out) { printf("ERR 0 %03u-%03u: no bulk endpoints on interface 0\n", bus_number, device_number); close(usb_fd); return 1; }

    /* 커널 usb-storage 떼기(붙어 있지 않으면 실패해도 무방) */
    driver_command.ifno = 0; driver_command.ioctl_code = USBDEVFS_DISCONNECT; driver_command.data = NULL;
    ioctl(usb_fd, USBDEVFS_IOCTL, &driver_command);
    if (ioctl(usb_fd, USBDEVFS_CLAIMINTERFACE, &interface_number) != 0) {
        printf("ERR %d claim %03u-%03u\n", errno, bus_number, device_number); close(usb_fd); return 1;
    }
    send_scsi(usb_fd, endpoint_out, endpoint_in, 0x12345678, allow_removal, sizeof(allow_removal));
    eject_status = send_scsi(usb_fd, endpoint_out, endpoint_in, 0x12345679, eject_medium, sizeof(eject_medium));
    if (eject_status < 0) {
        printf("ERR %d eject %03u-%03u\n", errno, bus_number, device_number);
        ioctl(usb_fd, USBDEVFS_RELEASEINTERFACE, &interface_number); close(usb_fd); return 1;
    }
    ioctl(usb_fd, USBDEVFS_RELEASEINTERFACE, &interface_number);
    close(usb_fd);
    if (eject_status == 0x100) printf("EJECT %03u-%03u (no status: likely switched)\n", bus_number, device_number);
    else printf("EJECT %03u-%03u status=%d\n", bus_number, device_number, eject_status);
    return 0;
}

/* unxz <입력.xz> <출력>: xz(LZMA2, CRC32) 로 압축한 드라이버 모듈을 풀어 출력 파일에 쓴다.
 * 패키지 용량을 줄이려고 모듈을 압축해 두고, 처음 올릴 때 한 번 풀어 둔다. 성공 0, 실패하면 출력 파일을 지운다 */
static int unxz_file(const char *input_path, const char *output_path)
{
    static uint8_t input_buffer[65536], output_buffer[65536];
    struct xz_buf stream_buffer;
    struct xz_dec *decoder;
    enum xz_ret result;
    const char *failure = NULL;
    FILE *input_file, *output_file;

    input_file = fopen(input_path, "rb");
    if (!input_file) { fprintf(stderr, "unxz: %s: %s\n", input_path, strerror(errno)); return 2; }
    output_file = fopen(output_path, "wb");
    if (!output_file) { fprintf(stderr, "unxz: %s: %s\n", output_path, strerror(errno)); fclose(input_file); return 2; }

    xz_crc32_init();
    decoder = xz_dec_init(XZ_DYNALLOC, 1u << 24);          /* 사전 최대 16 MiB(압축은 8 MiB) — 필요한 만큼만 잡음 */
    if (!decoder) { failure = "memory"; goto finish; }

    stream_buffer.in = input_buffer;   stream_buffer.in_pos = 0;  stream_buffer.in_size = 0;
    stream_buffer.out = output_buffer; stream_buffer.out_pos = 0; stream_buffer.out_size = sizeof(output_buffer);
    for (;;) {
        if (stream_buffer.in_pos == stream_buffer.in_size) {
            stream_buffer.in_size = fread(input_buffer, 1, sizeof(input_buffer), input_file);
            stream_buffer.in_pos = 0;
            if (ferror(input_file)) { failure = "read error"; break; }
        }
        result = xz_dec_run(decoder, &stream_buffer);
        if (stream_buffer.out_pos == sizeof(output_buffer) || result != XZ_OK) {
            if (fwrite(output_buffer, 1, stream_buffer.out_pos, output_file) != stream_buffer.out_pos) { failure = "write error"; break; }
            stream_buffer.out_pos = 0;
        }
        if (result == XZ_OK) continue;
        if (result != XZ_STREAM_END) {
            failure = result == XZ_MEM_ERROR ? "memory" : result == XZ_FORMAT_ERROR ? "not xz" :
                      result == XZ_OPTIONS_ERROR ? "unsupported options" : result == XZ_DATA_ERROR ? "corrupt data" :
                      result == XZ_BUF_ERROR ? "truncated" : "unsupported check";
        }
        break;
    }
finish:
    xz_dec_end(decoder);
    fclose(input_file);
    if (fclose(output_file) != 0 && !failure) failure = "write error";
    if (failure) { fprintf(stderr, "unxz: %s: %s\n", input_path, failure); unlink(output_path); return 1; }
    return 0;
}

int main(int argc, char **argv)
{
    if (argc == 3 && strcmp(argv[1], "halscan") == 0) return halscan(argv[2]);
    if (argc == 3 && strcmp(argv[1], "ksym") == 0) return ksym(argv[2]);
    if (argc >= 3 && strcmp(argv[1], "panicscan") == 0) return panicscan(argc - 2, argv + 2);
    if (argc == 4 && strcmp(argv[1], "tail") == 0) return tail_file(argv[2], atol(argv[3]));
    if (argc == 4 && strcmp(argv[1], "eject") == 0) return eject_device((unsigned)atoi(argv[2]), (unsigned)atoi(argv[3]));
    if (argc == 4 && strcmp(argv[1], "unxz") == 0) return unxz_file(argv[2], argv[3]);
    puts("usage: wifihelper halscan <file> | ksym <symbol> | panicscan <file>... | eject <bus> <dev> | tail <file> <bytes> | unxz <in.xz> <out>");
    return 2;
}
