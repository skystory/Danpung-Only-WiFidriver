# xz 해제 (XZ Embedded)

드라이버 모듈(`modules/*/*.ko.xz`)을 헤드유닛에서 풀기 위해 `wifihelper unxz` 에 넣은 xz 해제 코드입니다.
출처: XZ Embedded (https://github.com/tukaani-project/xz-embedded) — 라이선스는 `COPYING`(누구나 사용·수정·배포 가능, 0BSD 계열).
쓰는 파일만 그대로 복사했습니다(LZMA2 + CRC32, BCJ 필터 없음).

모듈 압축(빌드할 때): `xz --check=crc32 --lzma2=preset=9e,dict=8MiB -k <모듈>.ko`
