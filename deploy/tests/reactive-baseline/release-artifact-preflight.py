#!/usr/bin/env python3
"""核对待演练的本地应用制品和两版 Schema 来源。"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
from zipfile import BadZipFile, ZipFile


SCHEMA_PATHS = (
    ':(glob)backend/**/*.sql',
    ':(glob)deploy/mysql/**/*.sql',
    ':(glob)deploy/mysql/**/*.sh',
)


def git(*arguments):
    return subprocess.check_output(['git', *arguments], text=True).strip()


def version(revision):
    return git('rev-parse', '--verify', '--end-of-options', revision + '^{commit}')


def boot_package(path, digest):
    with path.open('rb') as source:
        actual = hashlib.file_digest(source, 'sha256').hexdigest()
        if actual != digest:
            raise ValueError(f'{path.name} SHA-256 differs from the recorded digest')
        source.seek(0)
        with ZipFile(source) as jar:
            manifest = jar.read('META-INF/MANIFEST.MF').decode('utf-8')
            if 'Main-Class: org.springframework.boot.loader.launch.' not in manifest:
                raise ValueError(f'{path.name} is missing the Spring Boot launcher')
            classes = any(name.startswith('BOOT-INF/classes/') and name.endswith('.class') for name in jar.namelist())
            if not classes:
                raise ValueError(f'{path.name} is missing packaged application classes')
        return {'name': path.name, 'bytes': os.fstat(source.fileno()).st_size, 'sha256': actual}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for role in ('candidate', 'rollback'):
        parser.add_argument(f'--{role}-jar', required=True, type=Path)
        parser.add_argument(f'--{role}-sha256', required=True)
        parser.add_argument(f'--{role}-revision', required=True)
    parser.add_argument('--evidence', required=True, type=Path)
    args = parser.parse_args()
    if not all(re.fullmatch('[0-9a-f]{64}', value) for value in (args.candidate_sha256, args.rollback_sha256)):
        parser.error('制品摘要需为 64 位小写 SHA-256')
    try:
        candidate = version(args.candidate_revision)
        rollback = version(args.rollback_revision)
        changed = git('diff', '--name-only', candidate, rollback, '--', *SCHEMA_PATHS).splitlines()
        candidate_package = boot_package(args.candidate_jar, args.candidate_sha256)
        rollback_package = boot_package(args.rollback_jar, args.rollback_sha256)
        if candidate == rollback or candidate_package['sha256'] == rollback_package['sha256']:
            raise ValueError('需要分别提供候选和专用回退制品')
    except (BadZipFile, KeyError, OSError, ValueError, subprocess.SubprocessError) as error:
        parser.exit(1, f'Artifact preflight failed: {error}\n')

    report = {
        'scope': 'local_artifact_preflight',
        'candidate': {'source_revision': candidate, **candidate_package},
        'rollback': {'source_revision': rollback, **rollback_package},
        'schema_sources': {'compared_paths': list(SCHEMA_PATHS), 'changed': changed},
        'target_release': 'pending_target_verification',
    }
    args.evidence.write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    if changed:
        parser.exit(2, 'Schema changes require a compatibility and rollback rehearsal\n')
    print('Local artifact digests and schema sources verified', flush=True)


if __name__ == '__main__':
    main()
