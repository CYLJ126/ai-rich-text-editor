"""Call the validator, password encoder and ACL serializer from the target app release."""
import hashlib
import json
import os
import shutil
import subprocess
import tempfile
from pathlib import Path, PurePosixPath
from zipfile import ZipFile

DIRECTORY = Path(__file__).resolve().parent
DEFAULT_JAR = DIRECTORY.parent / "backend/arte-app/target/arte-app-boot.jar"
SCHEMA_RESOURCE = "com/arte/article/contract/article-schema-v1.json"


class Bridge:
    def __init__(self, jar):
        self.jar = jar.resolve()

    def __enter__(self):
        self.directory = tempfile.TemporaryDirectory(prefix="arte-migration-java-")
        stage = Path(self.directory.name)
        try:
            with ZipFile(self.jar) as app:
                for entry in app.namelist():
                    if entry.startswith("BOOT-INF/lib/") and entry.endswith(".jar"):
                        dest = stage / "lib" / PurePosixPath(entry).name
                    elif entry.startswith("BOOT-INF/classes/") and entry.endswith(".class"):
                        dest = stage / "classes" / entry.removeprefix("BOOT-INF/classes/")
                    else:
                        continue
                    dest.parent.mkdir(parents=True, exist_ok=True)
                    with app.open(entry) as src, dest.open("wb") as dst:
                        shutil.copyfileobj(src, dst)
            article_jars = list((stage / "lib").glob("arte-article-*.jar"))
            if len(article_jars) != 1:
                raise ValueError("The target release must contain one arte-article library.")
            with ZipFile(article_jars[0]) as library:
                self.schema = json.loads(library.read(SCHEMA_RESOURCE))
            with self.jar.open("rb") as stream:
                self.release = hashlib.file_digest(stream, "sha256").hexdigest()
            classpath = os.pathsep.join((str(stage / "classes"), str(stage / "lib" / "*")))
            self.process = subprocess.Popen(
                ["java", "-cp", classpath, str(DIRECTORY / "RuntimeBridge.java")],
                stdin=subprocess.PIPE, stdout=subprocess.PIPE, encoding="utf-8",
            )
            return self
        except Exception:
            self.directory.cleanup()
            raise

    def __exit__(self, *_):
        try:
            self.process.stdin.close()
            self.process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait()
        finally:
            self.process.stdout.close()
            self.directory.cleanup()

    def call(self, op, **values):
        self.process.stdin.write(json.dumps({"op": op, **values}, ensure_ascii=False, allow_nan=False) + "\n")
        self.process.stdin.flush()
        line = self.process.stdout.readline()
        if not line:
            raise RuntimeError("Target Java runtime exited before returning a result.")
        return json.loads(line)
