"""Check the exact public source set. Optionally verify and stage four release assets."""

from __future__ import annotations

import argparse
import base64
import hashlib
import io
import json
from pathlib import Path
import re
import stat
import subprocess
import tempfile
import zipfile


ROOT = Path(__file__).absolute().parents[1]
SOURCE = 'source-export.json'
VERSION = r'(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)'
WORKFLOW = '.github/workflows/publish-android.yml'
REQUIRED = {
    '.gitattributes', 'README.md', 'app/build.gradle.kts', 'app/src/main/AndroidManifest.xml',
    'tests/verify_public_source.py', WORKFLOW,
}
FILES = ('README.md', '使用说明.md', 'LICENSE', 'build.gradle.kts', 'settings.gradle.kts',
         'gradle.properties', 'app/build.gradle.kts', 'app/proguard-rules.pro', 'build-debug.ps1',
         'build-release.ps1', 'Test-Apk.ps1', 'Build-State.ps1', 'prepare-toolchain.ps1',
         '.gitignore', '.gitattributes')
TREES = {
    'app/src/main': r'AndroidManifest\.xml|assets/update_probe\.py|java/cn/zzmllk/amadeus/(?:\w+/)*\w+\.kt|res/[\w-]+/\w+\.(?:xml|png)',
    'app/src/test': r'java/cn/zzmllk/amadeus/(?:\w+/)*\w+Test\.kt',
    'tests': r'Test-[\w-]+\.ps1|verify_public_source\.py',
    'licenses': r'[\w-]+\.txt',
    '.github': r'workflows/[\w.-]+\.ya?ml',
    'release-history': r'workflows/publish-release-v\d+\.\d+\.\d+\.yml',
}
FLAGS = (
    'publicDefaultsVerified', 'signatureVerified', 'signerContinuityVerified',
    'releaseBuildVerified', 'lintReleaseVerified', 'sourceManifestVerified',
)


def require(value, message):
    if not value:
        raise ValueError(message)


def record(pairs):
    result = {}
    for name, value in pairs:
        require(name not in result, 'duplicate JSON key')
        result[name] = value
    return result


def load(raw):
    data = json.loads(raw, object_pairs_hook=record)
    require(isinstance(data, dict), 'expected JSON object')
    return data


def semver(name):
    require(isinstance(name, str) and re.fullmatch(VERSION, name), 'expected a numeric X.Y.Z version')
    return tuple(int(x) for x in name.split('.'))


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def plain(path):
    meta = path.lstat()
    require(not stat.S_ISLNK(meta.st_mode) and
            not getattr(meta, 'st_file_attributes', 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT,
            'links and junctions are not public source files')
    return path


def read(name):
    path = Path(name)
    require(name and not path.anchor and '..' not in path.parts and name == path.as_posix()
            and '\\' not in name and ':' not in name, 'unsafe public path')
    target = ROOT
    for part in path.parts:
        target = plain(target / part)
    require(target.is_file(), 'expected a regular file')
    return target.read_bytes()


def archived_files(folder):
    for child in folder.iterdir():
        name = child.relative_to(ROOT).as_posix()
        if name in {'dist', '.gradle', '.kotlin', 'build', 'app/build'}:
            continue
        if plain(child).is_dir():
            yield from archived_files(child)
        else:
            yield name


def source_names():
    if not (ROOT / '.git').exists():
        names = set(archived_files(ROOT))
    else:
        # Include every tracked public path, including deleted or unstaged files.
        entries = subprocess.check_output(['git', 'ls-files', '--stage', '-z'], cwd=ROOT)
        names = set()
        for entry in entries.split(b'\0'):
            if not entry:
                continue
            meta, name = entry.decode('utf-8').split('\t', 1)
            mode, _, stage = meta.split()
            require(mode in {'100644', '100755'} and stage == '0', 'non-regular or unmerged Git entry')
            if not name.startswith('dist/'):
                names.add(name)
    require(SOURCE in names, 'source manifest is missing')
    names.remove(SOURCE)
    require(REQUIRED <= names, 'required public source missing')
    require({n for n in names if n.startswith('.github/workflows/')} == {WORKFLOW}, 'unexpected active workflow')
    for name in names:
        require(name in FILES or any(
            name.startswith(prefix + '/') and re.fullmatch(pattern, name[len(prefix) + 1:])
            for prefix, pattern in TREES.items()
        ), 'source path outside the public allowlist')
    require(len({n.casefold() for n in names}) == len(names), 'case-insensitive path collision')
    return names


def verify_source(name):
    semver(name)
    names = source_names()
    raw = read(SOURCE)
    manifest = load(raw)
    require(set(manifest) == {'canonical', 'files'} and manifest['canonical'] == 'Amadeus安卓端'
            and isinstance(manifest['files'], dict), 'invalid public source manifest')
    require(set(manifest['files']) == names, 'source set differs from manifest')
    for filename, expected in manifest['files'].items():
        require(digest(read(filename)) == expected, 'public source checksum mismatch')
    build = read('app/build.gradle.kts').decode('utf-8-sig')
    for field in ('versionName', 'versionCode'):
        require(len(re.findall(r'(?m)^\s*' + field + r'\s*=', build)) == 1, 'ambiguous version')
    require(re.findall(r'(?m)^\s*versionName\s*=\s*"([^"]+)"\s*$', build) == [name],
            'requested version differs from source')
    codes = re.findall(r'(?m)^\s*versionCode\s*=\s*([1-9][0-9]*)\s*$', build)
    require(len(codes) == 1, 'invalid versionCode')
    return int(codes[0]), len(names), digest(raw)


def verified_release(name):
    semver(name)
    filename = f'verification-{name}.json'
    raw = read('dist/' + filename)
    data = load(raw)
    require(data.get('package') == 'cn.zzmllk.amadeus' and data.get('version') == name
            and type(data.get('versionCode')) is int and data['versionCode'] > 0
            and data.get('apk') == f'dhy-server-console-{name}.apk'
            and all(data.get(flag) is True for flag in FLAGS), 'release verification incomplete')
    checksums = read(f'dist/SHA256SUMS-{name}.txt')
    sums = {}
    for row in checksums.decode('utf-8-sig').splitlines():
        match = re.fullmatch(r'([0-9a-f]{64})  ([A-Za-z0-9._-]+)', row)
        require(match and match[2] not in sums, 'malformed or duplicate checksum')
        sums[match[2]] = match[1]
    require(sums.get(filename) == digest(raw) and sums.get(data['apk']) == data.get('sha256')
            and data['apk'] in sums, 'release record checksum mismatch')
    return data, raw, sums, checksums


def check_progress(name, code, previous, tags):
    require(isinstance(previous, str) and previous.startswith('v') and semver(name) > semver(previous[1:]),
            'candidate must be newer than the latest release')
    require(previous in tags, 'latest release not found in tag inventory')
    for tag in tags:
        if tag.startswith('v') and re.fullmatch(VERSION, tag[1:]):
            require(semver(name) > semver(tag[1:]), 'existing or newer tag')
    prior, _, _, _ = verified_release(previous[1:])
    require(code > prior['versionCode'], 'versionCode must increase')


def release_assets(name, source, previous):
    code, count, fingerprint = source
    data, raw, sums, checksums = verified_release(name)
    require(data['versionCode'] == code and data.get('publicSourceFiles') == count
            and data.get('sourceManifestSha256') == fingerprint
            and data.get('signerContinuityReferenceVersion') == previous[1:],
            'release record differs from the reviewed source or signer reference')
    require(type(data.get('lintErrors')) is int and data['lintErrors'] == 0
            and type(data.get('jvmTestsPassed')) is int and data['jvmTestsPassed'] > 0,
            'test or lint verification incomplete')
    require(read(f'dist/release-notes-{name}.md').strip(), 'empty release notes')
    licenses = f'licenses-and-notices-{name}.zip'
    verification = f'verification-{name}.json'
    require(set(sums) == {data['apk'], licenses, verification}, 'unexpected release checksum entries')
    notices = read('dist/' + licenses)
    require(digest(notices) == sums[licenses], 'license checksum mismatch')
    with zipfile.ZipFile(io.BytesIO(notices)) as archive:
        require(any(not x.is_dir() and x.file_size > 0 for x in archive.infolist()) and
                sum(x.file_size for x in archive.infolist()) <= 64 * 1024 * 1024 and
                archive.testzip() is None, 'invalid licenses archive')
    parts = plain(plain(ROOT / 'dist') / ('chunks-' + name))
    files = sorted(p.name for p in parts.iterdir())
    require(0 < len(files) <= 100 and files == [f'part-{i:02d}.b64' for i in range(len(files))],
            'missing or unexpected package chunk')
    apk = bytearray()
    for part in files:
        encoded = read(f'dist/chunks-{name}/' + part)
        require(encoded.strip() and len(encoded) <= 2 * 1024 * 1024, 'invalid package chunk')
        apk.extend(base64.b64decode(b''.join(encoded.split()), validate=True))
    require(type(data.get('size')) is int and len(apk) == data['size'] and digest(apk) == data['sha256'],
            'APK checksum or size mismatch')
    with zipfile.ZipFile(io.BytesIO(apk)) as archive:
        require('AndroidManifest.xml' in archive.namelist() and 'classes.dex' in archive.namelist(),
                'invalid Android package structure')
    return {data['apk']: apk, licenses: notices, verification: raw, f'SHA256SUMS-{name}.txt': checksums}


def stage(output, assets):
    output = output.absolute()
    require(not output.exists() and ROOT.resolve() not in output.resolve().parents,
            'choose a fresh package directory outside the source tree')
    with tempfile.TemporaryDirectory(dir=output.parent) as folder:
        staged = Path(folder) / 'verified'
        staged.mkdir()
        for filename, data in assets.items():
            (staged / filename).write_bytes(data)
            require((staged / filename).read_bytes() == data, 'cannot verify staged package')
        staged.rename(output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--version', required=True)
    parser.add_argument('--previous')
    parser.add_argument('--tags', type=Path)
    parser.add_argument('--package-dir', type=Path)
    args = parser.parse_args()
    source = verify_source(args.version)
    if args.previous or args.tags or args.package_dir:
        require(args.previous and args.tags and args.package_dir,
                'provide --previous, --tags and --package-dir together')
        check_progress(args.version, source[0], args.previous, args.tags.read_text(encoding='utf-8').splitlines())
        stage(args.package_dir, release_assets(args.version, source, args.previous))
    print(json.dumps(dict(version=args.version, versionCode=source[0], publicSourceFiles=source[1],
                          sourceManifestSha256=source[2], assetsVerified=bool(args.package_dir))))


if __name__ == '__main__':
    try:
        main()
    except (ValueError, OSError, RecursionError, zipfile.BadZipFile, subprocess.CalledProcessError) as exc:
        raise SystemExit('Verification failed: ' + (str(exc) if type(exc) is ValueError else type(exc).__name__))
