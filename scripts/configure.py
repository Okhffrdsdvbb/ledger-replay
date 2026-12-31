"""Create local demo credentials. Existing configuration is never replaced."""
import os
from pathlib import Path
import secrets

target = Path(__file__).resolve().parents[1] / ".env"
try:
    fd = os.open(target, os.O_CREAT | os.O_WRONLY | os.O_EXCL, 0o600)
except FileExistsError:
    print("Keeping existing .env")
else:
    with os.fdopen(fd, "w", encoding="ascii", newline="\n") as f:
        f.write("DB_PASSWORD=" + secrets.token_hex(24) + "\n")
    print("Created .env for this local lab. Keep it out of version control.")
