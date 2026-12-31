#!/usr/bin/env python3
"""NEMESIS 패키지 ZIP 과 USB 설치 ZIP 을 dist/ 에 만들고, 만든 파일을 다시 열어 확인한다.

tools/build_app.py 가 상태 앱과 데몬을 만든 뒤 자동으로 실행한다.
package/ 의 파일은 모두 패키지에 그대로 들어가므로 필요 없는 파일을 두지 않는다."""
import hashlib
import io
import re
import xml.etree.ElementTree as ElementTree
import zipfile
from pathlib import Path

PROJECT_ROOT = Path(__file__).resolve().parents[1]
PACKAGE_ID = 'Danpung-Only-WiFidriver'
APP_ID = 'io.github.skystory.danpungwifi'
PACKAGE_FOLDER = PROJECT_ROOT / 'package'
DIST_FOLDER = PROJECT_ROOT / 'dist'
BUILT_FILES = {'app/DanpungWifiStatus.apk': PROJECT_ROOT / 'app/out/DanpungWifiStatus.apk',
               'bin/danpungwifi.dex': PROJECT_ROOT / 'app/out/danpungwifi.dex'}
MODULE_FOLDERS = ('nostack', 'stack')                       # 커널의 스택 보호 유무에 따라 골라 쓴다
DRIVER_NAMES = ('8812au', '8814au', '8821au', '8821cu', '8851bu', '8852au', '8852bu', '8852cu', '88x2bu')
XZ_MAGIC = b'\xfd7zXZ\x00'
ANDROID_NAMESPACE = '{http://schemas.android.com/apk/res/android}'
REQUIRED_PERMISSIONS = {'android.permission.GET_TASKS': '차량 펌웨어가 화면을 닫을 때 확인해, 없으면 상태 화면이 꺼집니다'}
METADATA_LIMITS = {'short-desc': 64, 'changelog': 64, 'detailed-desc': 256}     # 넘으면 NEMESIS 가 설치를 거부한다(글자 수)
FIXED_TIME = (2026, 12, 29, 0, 0, 0)                        # 같은 입력이면 같은 ZIP 이 나오게


def is_executable(entry_name):
    return entry_name.endswith('.sh') or entry_name.startswith('bin/')


def build_zip(zip_entries):
    zip_buffer = io.BytesIO()
    with zipfile.ZipFile(zip_buffer, 'w') as archive:
        for entry_name, entry_data in zip_entries.items():
            entry_info = zipfile.ZipInfo(entry_name, FIXED_TIME)
            entry_info.create_system = 3                    # 유닉스 권한을 남긴다
            entry_info.external_attr = (0o100755 if is_executable(entry_name) else 0o100644) << 16
            entry_info.compress_type = zipfile.ZIP_STORED if entry_name.endswith(('.apk', '.zip', '.xz')) else zipfile.ZIP_DEFLATED
            archive.writestr(entry_info, entry_data)
    return zip_buffer.getvalue()


def metadata_value(metadata, key):
    return re.search(rf'^{re.escape(key)}="?(.*?)"?$', metadata, re.M).group(1)


def expected_modules():
    return {f'modules/{folder}/{driver}.ko.xz' for folder in MODULE_FOLDERS for driver in DRIVER_NAMES} \
        | {f'modules/{folder}/bcmdhd.ko' for folder in MODULE_FOLDERS}


def check_app_permissions():
    manifest_root = ElementTree.parse(PROJECT_ROOT / 'app/AndroidManifest.xml').getroot()
    declared_permissions = {permission.get(ANDROID_NAMESPACE + 'name') for permission in manifest_root.iter('uses-permission')}
    for permission_name, reason in REQUIRED_PERMISSIONS.items():
        if permission_name not in declared_permissions:
            raise SystemExit(f'app/AndroidManifest.xml 에 {permission_name} 권한이 없습니다. {reason}')


def check_sources(metadata, package_entries):
    check_app_permissions()
    for key, limit in METADATA_LIMITS.items():
        length = len(metadata_value(metadata, key))
        if length > limit:
            raise SystemExit(f'package/NEMESIS.data 의 {key} 가 {length}자입니다. {limit}자까지 쓸 수 있습니다')
    packaged_modules = {name for name in package_entries if name.startswith('modules/')}
    if packaged_modules != expected_modules():
        missing_modules = sorted(expected_modules() - packaged_modules)
        unknown_modules = sorted(packaged_modules - expected_modules())
        raise SystemExit(f'package/modules 를 확인하세요. 없는 파일 {missing_modules}, 넣지 않는 파일 {unknown_modules}\n'
                         '없는 모듈은 GitHub 릴리스의 -nemesis.zip 에서 꺼낼 수 있습니다')
    for entry_name, entry_data in package_entries.items():
        if entry_name.endswith('.ko.xz') and not entry_data.startswith(XZ_MAGIC):
            raise SystemExit(f'package/{entry_name} 이 xz 파일이 아닙니다')
        if (entry_name.endswith(('.sh', '.data')) or entry_name == 'bin/hal-gate') and b'\r' in entry_data:
            raise SystemExit(f'package/{entry_name} 의 줄바꿈이 CRLF 입니다. LF 로 저장하세요')


def verify_package(package_data, metadata, version):
    with zipfile.ZipFile(io.BytesIO(package_data)) as package:
        assert package.testzip() is None
        package_names = set(package.namelist())
        for key in ('favicon', 'preinstall', 'postinstall', 'preuninstall', 'tool'):
            assert metadata_value(metadata, key) in package_names, f'{key} 파일 없음'
        for script_name in re.findall(r'^path=(.+)$', metadata, re.M):
            assert script_name in package_names, f'{script_name} 없음'
        assert package.read('bin/danpungwifi.dex').startswith(b'dex\n'), '데몬이 dex 파일이 아닙니다'
        with zipfile.ZipFile(io.BytesIO(package.read('app/DanpungWifiStatus.apk'))) as apk:
            manifest = apk.read('AndroidManifest.xml')
            for required_text in (APP_ID, version):
                assert required_text.encode('utf-16le') in manifest or required_text.encode() in manifest, f'APK 에 {required_text} 없음'
            for permission_name, reason in REQUIRED_PERMISSIONS.items():
                if permission_name.encode('utf-16le') not in manifest and permission_name.encode() not in manifest:
                    raise SystemExit(f'만든 APK 에 {permission_name} 권한이 없습니다. {reason}')
            assert any(name.startswith('META-INF/') and name.endswith('.RSA') for name in apk.namelist()), 'v1 서명 없음'
    assert metadata_value(metadata, 'id') == PACKAGE_ID
    assert metadata_value(metadata, 'package') == APP_ID


def main():
    metadata = (PACKAGE_FOLDER / 'NEMESIS.data').read_text(encoding='utf-8')
    version = metadata_value(metadata, 'package-version')
    package_entries = {'NEMESIS.data': metadata.encode()}
    for package_file in sorted(PACKAGE_FOLDER.rglob('*')):
        entry_name = package_file.relative_to(PACKAGE_FOLDER).as_posix()
        if package_file.is_file() and entry_name != 'NEMESIS.data' and package_file.name != 'desktop.ini':
            package_entries[entry_name] = package_file.read_bytes()
    check_sources(metadata, package_entries)
    package_entries.update({entry_name: built_file.read_bytes() for entry_name, built_file in BUILT_FILES.items()})
    package_data = build_zip(package_entries)
    verify_package(package_data, metadata, version)

    package_path = f'packages/{PACKAGE_ID}.zip'
    usb_metadata = f'[nemesis]\nversion=1.0\ntype=install\npath={package_path}\n'
    usb_data = build_zip({'NEMESIS.data': usb_metadata.encode(), package_path: package_data})

    DIST_FOLDER.mkdir(exist_ok=True)
    for release_name, release_data in ((f'{PACKAGE_ID}-{version}-nemesis.zip', package_data), (f'{PACKAGE_ID}-{version}-usb.zip', usb_data)):
        (DIST_FOLDER / release_name).write_bytes(release_data)
        print(f'{hashlib.sha256(release_data).hexdigest()}  dist/{release_name}')


if __name__ == '__main__':
    main()
