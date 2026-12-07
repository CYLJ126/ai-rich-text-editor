"""Build the frozen replay overlay against the chosen Spring Boot JAR."""
import argparse
from hashlib import file_digest
from io import BytesIO
import os
from pathlib import Path
import re
from subprocess import run
from tempfile import TemporaryDirectory
from zipfile import ZipFile

HERE = Path(__file__).resolve().parent
TEST = HERE.parents[2]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--base-jar', required=True, type=Path)
    parser.add_argument('--output', default=TEST / '.local/r01/coverage-eval.jar', type=Path)
    args = parser.parse_args()
    if args.output.resolve() == args.base_jar.resolve() or args.output.exists():
        parser.error('Select a new output path distinct from the base JAR')
    javac = Path(os.environ['JAVA_HOME']) / 'bin/javac' if os.environ.get('JAVA_HOME') else 'javac'
    os.umask(0o077)
    with TemporaryDirectory(prefix='arte-eval-build-') as temp, ZipFile(args.base_jar) as base:
        work = Path(temp)
        libs = work / 'lib'
        libs.mkdir()
        for entry in base.infolist():
            if re.fullmatch(r'BOOT-INF/lib/[^/]+\.jar', entry.filename):
                (libs / Path(entry.filename).name).write_bytes(base.read(entry))
            elif entry.filename.startswith('BOOT-INF/classes/') and entry.filename.endswith('.class'):
                target = work / entry.filename
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(base.read(entry))
        ai, = (e for e in base.infolist() if re.fullmatch(r'BOOT-INF/lib/arte-ai-[^/]+\.jar', e.filename))
        classes = work / 'classes'
        classes.mkdir()
        run([str(javac), '--release', '21', '-proc:none', '-parameters', '-cp',
             os.pathsep.join((str(libs / '*'), str(work / 'BOOT-INF/classes'))), '-d', str(classes),
             str(HERE / 'HttpSseExchange.java'), str(HERE / 'FrozenOutputCapController.java')], check=True)
        replacements = {entry.relative_to(classes).as_posix(): entry.read_bytes()
                        for entry in classes.rglob('HttpSseExchange*.class')}
        assert replacements
        app_classes = list(classes.rglob('FrozenOutputCapController*.class'))
        assert app_classes
        inner = BytesIO()
        with ZipFile(BytesIO(base.read(ai))) as original, ZipFile(inner, 'w') as patched:
            for entry in original.infolist():
                content = replacements.pop(entry.filename, None)
                patched.writestr(entry, original.read(entry) if content is None else content)
            for name, content in replacements.items():
                patched.writestr(name, content)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        with args.output.open('xb') as sink, ZipFile(sink, 'w') as merged:
            for entry in base.infolist():
                merged.writestr(entry, inner.getvalue() if entry.filename == ai.filename else base.read(entry))
            for entry in app_classes:
                name = 'BOOT-INF/classes/' + entry.relative_to(classes).as_posix()
                assert name not in base.namelist(), 'Supply a base JAR without the evaluation controller'
                merged.write(entry, name)
    with args.output.open('rb') as artifact:
        print(args.output, file_digest(artifact, 'sha256').hexdigest())


if __name__ == '__main__':
    main()
