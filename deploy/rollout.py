"""Offline, application-only updates for an existing Linux HTTPS full installation."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time

APPS = ("server", "ai", "analytics", "notifications", "users", "companies",
        "jobs", "resumes", "applications", "fairs", "gateway")
INFRA = {"db", "redis", "mongo", "search", "objects", "kafka", "nacos"}
FILES = ("compose.yaml", "compose.search.yaml", "compose.tasks.yaml",
         "compose.discovery.yaml", "compose.https.yaml")
STATE = Path(".rollout")
IMAGE = re.compile(r"(?m)^    image: zhipingv2/([a-z]+):(local|zp-[0-9a-f]{64})$")
COMPATIBILITY = "zhipingv2-https-full-additive-v1"


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def run(*args, timeout=300, **kwargs):
    # Never echo expanded Compose config, environment variables or inspect JSON.
    result = subprocess.run(args, timeout=timeout, stdout=kwargs.pop("stdout", subprocess.PIPE),
                            stderr=subprocess.PIPE, **kwargs)
    if result.returncode:
        raise RuntimeError("Command failed: " + " ".join(args[:3]))
    return (result.stdout or b"").decode().strip()


def compose(*args):
    return run("docker", "compose", *args)


def checksum(path):
    digest = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def atomic(path, data):
    with tempfile.NamedTemporaryFile(dir=path.parent, mode="w", delete=False) as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())
    os.replace(f.name, path)


def write(path, data):
    atomic(path, json.dumps(data, sort_keys=True, indent=2) + "\n")


def layout():
    digest = hashlib.sha256()
    names = []
    for name in FILES:
        path = Path(name)
        require(path.is_file() and not path.is_symlink(), "Invalid Compose file")
        data = path.read_text()
        names.extend(app for app, tag in IMAGE.findall(data))
        digest.update(IMAGE.sub(r"    image: zhipingv2/\1:local", data).encode())
    require(sorted(names) == sorted(APPS), "Expected the eleven shipped application images")
    return digest.hexdigest()


def select_images(images):
    for name in ("compose.yaml", "compose.discovery.yaml"):
        path = Path(name)
        text = IMAGE.sub(lambda m: "    image: " + images[m[1]], path.read_text())
        atomic(path, text)


def pin(ids):
    images = {}
    for name in APPS:
        uid = ids[name]
        require(re.fullmatch("sha256:[a-f0-9]{64}", uid), "Invalid image ID")
        ref = f"zhipingv2/{name}:zp-{uid[7:]}"
        run("docker", "tag", uid, ref)
        images[name] = ref
    return images


def validate(images):
    require(set(images) == set(APPS), "Incomplete image set")
    for name, ref in images.items():
        require(re.fullmatch(f"zhipingv2/{name}:zp-[a-f0-9]{{64}}", ref), "Invalid image reference")
        uid = run("docker", "image", "inspect", "--format", "{{.Id}}", ref)
        require(uid == "sha256:" + ref[-64:], "Image ID mismatch: " + name)


def pack(folder):
    folder.mkdir(parents=True, exist_ok=False)
    ids = {name: run("docker", "image", "inspect", "--format", "{{.Id}}",
                     f"zhipingv2/{name}:local") for name in APPS}
    images = pin(ids)
    archive = folder / "apps.tar.gz"
    with archive.open("xb") as output:
        with subprocess.Popen(["docker", "save", *images.values()], stdout=subprocess.PIPE) as save:
            try:
                run("gzip", "-1", stdin=save.stdout, stdout=output)
            finally:
                save.stdout.close()
            require(save.wait() == 0, "Cannot export applications")
    manifest = folder / "manifest.json"
    write(manifest, dict(compatibility=COMPATIBILITY, layout=layout(),
                         sha256=checksum(archive), images=images))
    print("UPDATE MANIFEST SHA256", checksum(manifest), flush=True)


def load(folder, expected):
    manifest = folder / "manifest.json"
    require(checksum(manifest) == expected, "Manifest checksum mismatch")
    data = json.loads(manifest.read_text())
    require(data["compatibility"] == COMPATIBILITY and data["layout"] == layout(),
            "Unsupported configuration or migration")
    archive = folder / "apps.tar.gz"
    require(checksum(archive) == data["sha256"], "Archive checksum mismatch")
    run("docker", "load", "-i", str(archive), timeout=600)
    validate(data["images"])
    return data["images"]


def containers():
    ids = compose("ps", "--all", "--quiet").split()
    require(ids, "No Compose containers")
    rows = {}
    # Some infra containers have no Health field. Never print inspect output or env.
    for item in json.loads(run("docker", "container", "inspect", *ids)):
        labels = item["Config"]["Labels"]
        name = labels["com.docker.compose.service"]
        directory = labels["com.docker.compose.project.working_dir"]
        require(Path(directory).resolve() == Path.cwd() and name not in rows,
                "Project directory or container count does not match")
        state = item["State"]
        fallback = "none" if name in ("objects", "nacos") else "missing"
        health = (state.get("Health") or {}).get("Status", fallback)
        rows[name] = (item["Image"], item["Id"], state["Status"], health)
    return rows


def healthy(row):
    return row[2] == "running" and row[3] in ("healthy", "none")


def wait(names, images, timeout):
    end = time.monotonic() + timeout
    while True:
        rows = containers()
        pending = []
        for name in names:
            row = rows[name]
            require(row[0] == "sha256:" + images[name][-64:], "Unexpected image: " + name)
            require(row[2] not in ("exited", "dead", "restarting") and row[3] != "unhealthy",
                    "Unhealthy container: " + name)
            if not healthy(row) or row[3] == "none":
                pending.append(name)
        if not pending:
            return
        require(time.monotonic() < end, "Readiness timeout: " + ",".join(pending))
        time.sleep(3)


def activate(images):
    validate(images)
    compose("stop", "-t", "15", "gateway")
    select_images(images)
    for names in (APPS[:-1], ("gateway",)):
        compose("up", "-d", "--no-deps", "--no-build", "--pull", "never", *names)
        wait(names, images, 210 if "gateway" not in names else 90)
    # Check a real read through TLS, allowing service registration to converge.
    for _ in range(30):
        try:
            body = compose("exec", "-T", "gateway", "curl", "-kfSs", "--max-time", "6",
                           "-H", "X-Zhiping-Request: web", "https://127.0.0.1:8090/api/workspace")
            view = json.loads(body)
            if (view.get("companySource") == "companies-service" and
                    view.get("fairSource") == "fairs-service" and "demoLogin" not in view):
                return
        except (RuntimeError, ValueError):
            pass
        time.sleep(2)
    raise RuntimeError("HTTPS workspace check failed")


def switch(args):
    require(Path(".env").is_file() and Path(".private/accounts").is_file(),
            "Run in the existing HTTPS installation directory")
    configured = ":".join(FILES)
    require("COMPOSE_FILE=" + configured in Path(".env").read_text().splitlines()
            and os.getenv("COMPOSE_FILE", configured) == configured, "HTTPS full layout required")
    os.environ["COMPOSE_FILE"] = configured
    compose("config", "-q")
    pending = STATE / "pending.json"
    previous = STATE / "previous.json"
    if args.action == "recover":
        state = json.loads(pending.read_text())
        require(state["layout"] == layout(), "Configuration changed during update")
        rows = containers()
        require(all(name in rows and rows[name][1] == state["infra"][name] and healthy(rows[name])
                    for name in INFRA), "Infrastructure changed or unavailable. Check the original project")
        activate(state["images"])
        pending.unlink()
        print("RECOVERED original application images")
        return
    require(not pending.exists(), "Incomplete update. Inspect the project and run recover first")
    rows = containers()
    require(set(rows) == set(APPS) | INFRA and all(map(healthy, rows.values())),
            "All eighteen existing services must be ready")
    require(compose("exec", "-T", "server", "printenv", "ZHIPING_ACCESS") == "https",
            "Running server must already use HTTPS")
    current = pin({name: rows[name][0] for name in APPS})
    if args.action == "apply":
        target = load(args.package, args.sha256)
    else:
        state = json.loads(previous.read_text())
        require(state["layout"] == layout() and state["replacement"] == current,
                "Previous deployment does not match the running release")
        target = state["images"]
    validate(target)
    require(target != current, "Requested version is already active")
    state = dict(images=current, replacement=target, layout=layout(),
                 infra={name: rows[name][1] for name in INFRA})
    write(pending, state)
    try:
        compose("stop", "-t", "15", "gateway")
        snapshot = Path(run("bash", "deploy/backup.sh", timeout=600))
        require(snapshot.resolve().parent == Path("backups").resolve() and
                (snapshot / "layout").read_text().strip() == "https-full", "Unexpected backup")
        run("sha256sum", "-c", "SHA256SUMS", cwd=snapshot)
        print("BACKUP verified", snapshot.name, flush=True)
        state["snapshot"] = str(snapshot)
        activate(target)
        write(previous, state)
    except (Exception, KeyboardInterrupt) as error:
        print("UPDATE FAILED", error, file=sys.stderr, flush=True)
        activate(current)
        pending.unlink()
        print("AUTO-ROLLBACK verified", flush=True)
        return 1
    pending.unlink()
    print("ACTIVATED", args.action, flush=True)
    return 0


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    commands.add_parser("pack").add_argument("package", type=Path)
    apply = commands.add_parser("apply")
    apply.add_argument("package", type=Path)
    apply.add_argument("sha256")
    commands.add_parser("rollback")
    commands.add_parser("recover")
    args = parser.parse_args()
    if args.action == "pack":
        return pack(args.package)
    STATE.mkdir(exist_ok=True)
    with Path(".private/rotation.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        return switch(args)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, KeyError, RuntimeError, subprocess.TimeoutExpired) as error:
        print("STOP", error, file=sys.stderr)
        if (STATE / "pending.json").exists():
            print("Unverified state. Keep the service private and check recover.", file=sys.stderr)
        sys.exit(2)
