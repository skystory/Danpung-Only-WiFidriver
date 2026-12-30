#!/usr/bin/env python3
"""NEMESIS 패키지 빌드: 시험 → 앱(aapt → javac → d8 → zipalign → apksigner) → 데몬 dex → dist/ 에 설치 ZIP 2개

Windows 에서는 build.bat, Linux·GitHub Actions 에서는 python3 tools/build_app.py 로 실행한다.
이 파일은 NEMESIS 패키지 3개에서 모두 같고, 프로젝트마다 다른 값은 tools/project.json 에 있다.

환경 변수
  PLATFORM_JAR  android.jar (API 19 이상)
  BUILD_TOOLS   Android SDK build-tools 폴더. 없으면 PATH 의 aapt·zipalign·apksigner 와 D8_JAR 를 쓴다
  D8_JAR        com.android.tools.r8.D8 이 든 jar (BUILD_TOOLS 가 있으면 필요 없음)
"""
import argparse
import fnmatch
import json
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

PROJECT_ROOT = Path(__file__).resolve().parents[1]
BUILD_CONFIG = json.loads((PROJECT_ROOT / 'tools/project.json').read_text(encoding='utf-8'))['build']
MIN_API = '19'                                       # Android 4.4 헤드유닛


def require_environment(variable_name):
    value = os.environ.get(variable_name)
    if not value:
        sys.exit(f'환경 변수 {variable_name} 을(를) 지정하세요')
    return value


def run(*command, **options):
    completed = subprocess.run([str(part) for part in command], **options)
    if completed.returncode != 0:
        sys.exit(f'실패({completed.returncode}): {Path(str(command[0])).name} {" ".join(str(part) for part in command[1:4])} …')
    return completed


def find_tool(tool_name):
    """aapt, zipalign 실행 파일"""
    build_tools = os.environ.get('BUILD_TOOLS')
    tool_path = shutil.which(tool_name, path=build_tools) if build_tools else shutil.which(tool_name)
    if not tool_path:
        sys.exit(f'{tool_name} 을(를) 찾지 못했습니다. BUILD_TOOLS 를 확인하세요')
    return tool_path


def apksigner_command():
    # Windows 의 apksigner.bat 대신 jar 를 바로 실행한다
    build_tools = os.environ.get('BUILD_TOOLS')
    if build_tools and (Path(build_tools) / 'lib/apksigner.jar').exists():
        return ['java', '-jar', Path(build_tools) / 'lib/apksigner.jar']
    return [find_tool('apksigner')]


def d8_jar():
    build_tools = os.environ.get('BUILD_TOOLS')
    if build_tools and (Path(build_tools) / 'lib/d8.jar').exists():
        return Path(build_tools) / 'lib/d8.jar'
    return Path(require_environment('D8_JAR'))


def write_argument_file(argument_file, paths):
    """파일이 많아도 명령이 길어지지 않게 목록 파일로 넘긴다"""
    argument_file.write_text('\n'.join(f'"{path.as_posix()}"' for path in paths) + '\n', encoding='utf-8')
    return f'@{argument_file}'


def compile_dex(java_files, work_folder, platform_jar):
    """자바 소스를 API 19 용 classes.dex 로 만든다"""
    classes_folder, dex_folder = work_folder / 'classes', work_folder / 'dex'
    classes_folder.mkdir(parents=True)
    dex_folder.mkdir()
    run('javac', '-encoding', 'UTF-8', '-source', '8', '-target', '8', '-Xlint:-options', '-bootclasspath', platform_jar,
        '-d', classes_folder, write_argument_file(work_folder / 'sources.txt', java_files))
    classes_jar = work_folder / 'classes.jar'
    with zipfile.ZipFile(classes_jar, 'w') as archive:
        for class_file in sorted(classes_folder.rglob('*.class')):
            archive.write(class_file, class_file.relative_to(classes_folder).as_posix())
    run('java', '-cp', d8_jar(), 'com.android.tools.r8.D8', '--release', '--min-api', MIN_API, '--lib', platform_jar,
        '--output', dex_folder, classes_jar)
    return dex_folder / 'classes.dex'


def copy_resources(app_config, target_folder):
    """앱에 넣을 리소스만 복사한다. resourceExclude 에 맞는 파일은 resourceKeep 에 있을 때만 넣는다"""
    resource_folder = PROJECT_ROOT / app_config['resources']
    for resource_file in sorted(path for path in resource_folder.rglob('*') if path.is_file() and path.name != 'desktop.ini'):
        resource_name = resource_file.relative_to(resource_folder).as_posix()
        is_excluded = any(fnmatch.fnmatch(resource_name, pattern) for pattern in app_config.get('resourceExclude', ()))
        if is_excluded and resource_name not in app_config.get('resourceKeep', ()):
            continue
        target_file = target_folder / resource_name
        target_file.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(resource_file, target_file)


def build_app(app_config, work_folder, platform_jar, is_unsigned):
    resources, generated = work_folder / 'res', work_folder / 'generated'
    generated.mkdir(parents=True)
    copy_resources(app_config, resources)
    unsigned_apk, aligned_apk = work_folder / 'unsigned.apk', work_folder / 'aligned.apk'

    aapt_command = [find_tool('aapt'), 'package', '-f', '-M', PROJECT_ROOT / app_config['manifest'], '-S', resources,
                    '-I', platform_jar, '-J', generated, '-F', unsigned_apk]
    if app_config.get('assets'):
        aapt_command += ['-A', PROJECT_ROOT / app_config['assets']]
    run(*aapt_command)

    java_files = sorted((PROJECT_ROOT / app_config['sources']).rglob('*.java')) + sorted(generated.rglob('*.java'))
    dex_file = compile_dex(java_files, work_folder / 'app', platform_jar)
    with zipfile.ZipFile(unsigned_apk, 'a', zipfile.ZIP_DEFLATED) as archive:
        archive.write(dex_file, 'classes.dex')
    run(find_tool('zipalign'), '-f', '4', unsigned_apk, aligned_apk)

    signed_apk = PROJECT_ROOT / app_config['output']
    signed_apk.parent.mkdir(parents=True, exist_ok=True)
    if is_unsigned:
        shutil.copyfile(aligned_apk, signed_apk.with_name(f'{signed_apk.stem}-unsigned.apk'))
        return
    keystore = Path(os.environ.get('RELEASE_KEYSTORE') or PROJECT_ROOT / app_config['keystore'])
    if not keystore.exists():
        sys.exit(f'서명 키가 없습니다: {keystore}')
    key_password = os.environ.get('KEYSTORE_PASSWORD') or app_config['keystorePassword']
    run(*apksigner_command(), 'sign', '--ks', keystore, '--ks-key-alias', app_config['keyAlias'], '--ks-pass', f'pass:{key_password}',
        '--min-sdk-version', MIN_API, '--v1-signing-enabled', 'true', '--v2-signing-enabled', 'true', '--v4-signing-enabled', 'false',
        '--out', signed_apk, aligned_apk)
    run(*apksigner_command(), 'verify', '--min-sdk-version', MIN_API, signed_apk)
    print(f'{app_config["output"]} 서명 확인')


def build_daemon(daemon_config, work_folder, platform_jar):
    """앱 없이 app_process 로 실행하는 데몬(dex)"""
    java_files = sorted((PROJECT_ROOT / daemon_config['sources']).rglob('*.java'))
    dex_file = compile_dex(java_files, work_folder / 'daemon', platform_jar)
    output_file = PROJECT_ROOT / daemon_config['output']
    output_file.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(dex_file, output_file)
    print(f'{daemon_config["output"]} 생성')


def run_tests(test_config, work_folder, platform_jar):
    """javaClasses 는 어디서나, linuxJavaClasses 와 차량 셸(mksh) 시험은 mksh 가 있는 Linux 에서만 한다"""
    vehicle_shell = shutil.which('mksh') if os.name != 'nt' else None
    test_classes = work_folder / 'tests'
    test_classes.mkdir()
    java_files = [java_file for pattern in test_config['javaSources'] for java_file in sorted(PROJECT_ROOT.glob(pattern))]
    run('javac', '-encoding', 'UTF-8', '-nowarn', '-Xlint:-options', '-cp', platform_jar, '-d', test_classes,
        write_argument_file(work_folder / 'test-sources.txt', java_files))
    class_path = f'{test_classes}{os.pathsep}{platform_jar}'
    linux_only_classes = test_config.get('linuxJavaClasses', [])
    for test_class in test_config['javaClasses'] + (linux_only_classes if os.name != 'nt' else []):
        run('java', '-Dfile.encoding=UTF-8', '-Dstdout.encoding=UTF-8', '-cp', class_path, test_class, cwd=PROJECT_ROOT)

    if not vehicle_shell:
        skipped_count = len(test_config['shellTests']) + (len(linux_only_classes) if os.name == 'nt' else 0)
        print(f'이 PC 에서 할 수 없는 시험 {skipped_count}개를 건너뜁니다 (Linux 와 차량 셸 mksh 가 필요함)')
        return
    test_environment = dict(os.environ, TEST_SHELL=vehicle_shell, TEST_CLASSES=class_path, PLATFORM_JAR=str(platform_jar), PYTHONDONTWRITEBYTECODE='1')
    for shell_test in test_config['shellTests']:
        run(sys.executable, PROJECT_ROOT / shell_test, cwd=PROJECT_ROOT, env=test_environment)


def main():
    argument_parser = argparse.ArgumentParser(description='NEMESIS 패키지 빌드')
    argument_parser.add_argument('--skip-tests', action='store_true', help='시험을 건너뛴다')
    argument_parser.add_argument('--unsigned', action='store_true', help='서명 없이 컴파일만 확인한다(설치 ZIP 은 만들지 않음)')
    options = argument_parser.parse_args()
    platform_jar = Path(require_environment('PLATFORM_JAR'))

    with tempfile.TemporaryDirectory(prefix='nemesis-build-') as temporary_folder:
        work_folder = Path(temporary_folder)
        if BUILD_CONFIG.get('tests') and not options.skip_tests:
            run_tests(BUILD_CONFIG['tests'], work_folder, platform_jar)
        build_app(BUILD_CONFIG['app'], work_folder, platform_jar, options.unsigned)
        if BUILD_CONFIG.get('daemon'):
            build_daemon(BUILD_CONFIG['daemon'], work_folder, platform_jar)
    if not options.unsigned:
        run(sys.executable, '-B', PROJECT_ROOT / 'tools/package_release.py')


if __name__ == '__main__':
    main()
