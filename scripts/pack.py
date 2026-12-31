"""Build a small deployment archive from a verified Maven package. No local .env is included."""
import gzip
import hashlib
import io
from pathlib import Path
import tarfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
FILES = ["Dockerfile", ".dockerignore", "compose.yaml", "target/ledger-replay.jar",
         "scripts/configure.py", "scripts/history.py", "scripts/load.py", "scripts/probe.py",
         "scripts/test_history.py", "scripts/verify_restore.sql", "docs/deploy.md",
         "evidence/history.json.gz"]


def build():
    jar = ROOT / "target/ledger-replay.jar"
    with zipfile.ZipFile(jar) as artifact:
        names = artifact.namelist()
        if "BOOT-INF/classes/static/index.html" not in names or any(
                name.endswith(("/CrashChild.class", "/LedgerTest.class", "/.env")) for name in names):
            raise ValueError("unexpected application contents")
    path = ROOT / "target/ledger-replay-deploy.tar.gz"
    with path.open("wb") as raw, gzip.GzipFile(fileobj=raw, filename="", mode="wb", mtime=0) as zipped:
        with tarfile.open(fileobj=zipped, mode="w") as tar:
            for name in FILES:
                data = (ROOT / name).read_bytes()
                entry = tarfile.TarInfo("ledger-replay/" + name)
                entry.size = len(data)
                entry.mode = 0o644
                tar.addfile(entry, io.BytesIO(data))
    digest = hashlib.sha256(path.read_bytes()).hexdigest()
    path.with_suffix(".gz.sha256").write_text(f"{digest}  {path.name}\n", encoding="ascii", newline="\n")
    print(f"{path.name}  {digest}")


if __name__ == "__main__":
    build()
