"""Read-only preflight shared by both disposable observation runners."""
import hashlib
import re
import stat
from pathlib import Path
from uuid import UUID

MARKER = ".traces-observation-fixture"
JAVA_OPTION_ENV = ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")


def attributes(path):
    try:
        return path.lstat()
    except FileNotFoundError:
        return None


def regular_file(path):
    info = attributes(path)
    return info is not None and stat.S_ISREG(info.st_mode)


def owned_root(given, repo):
    root = given.absolute()
    attempts = repo.resolve() / "build/qualification/attempts"
    if root.name != "native" or root.parent.parent != attempts or root.resolve(strict=True) != root or not root.is_dir():
        raise ValueError("observation requires a real repository-owned attempts/<uuid>/native directory")
    if str(UUID(root.parent.name)) != root.parent.name:
        raise ValueError("observation attempt must use its canonical UUID")
    return root


def literal_properties(path):
    """Accept a simple, unambiguous subset of java.util.Properties, not a line search."""
    if not regular_file(path):
        raise ValueError("expected regular fixture server.properties")
    with path.open("rb") as stream:
        raw = stream.read(64 * 1024 + 1)
    if len(raw) > 64 * 1024:
        raise ValueError("fixture properties exceed the preflight byte limit")
    props = {}
    for physical in re.split(r"\r\n?|\n", raw.decode("iso-8859-1")):
        line = physical.lstrip(" \t\f")
        if not line or line.startswith(("#", "!")):
            continue
        if (len(line) - len(line.rstrip("\\"))) % 2:
            raise ValueError("fixture properties must not use continuations")
        match = re.fullmatch(r"([A-Za-z0-9_.-]+)[ \t\f]*=[ \t\f]*(.*)", line)
        if not match or match[1] in props:
            raise ValueError("fixture properties require literal unique key=value entries")
        props[match[1]] = match[2]
    return props


def validate_server_properties(path, world_name):
    props = literal_properties(path)
    for key, expected in (("online-mode", "false"), ("level-name", world_name), ("server-ip", "127.0.0.1")):
        if props.get(key) != expected:
            raise ValueError(f"fixture requires literal {key}={expected}")
    if any(props.get(key, "false") != "false" for key in ("enable-rcon", "enable-query")):
        raise ValueError("fixture forbids auxiliary server listeners")
    literal = props.get("server-port", "")
    if not re.fullmatch(r"[1-9][0-9]{0,4}", literal) or int(literal) > 65535:
        raise ValueError("fixture needs an exact local server port")
    return int(literal)


def validate_launch(spec, expected, server, root, port, two_clients=False):
    info = attributes(expected)
    if info is not None and not stat.S_ISDIR(info.st_mode):
        raise ValueError(f"launch directory is not an owned directory: {expected}")
    if Path(spec["cwd"]) != expected or expected.resolve() != expected:
        raise ValueError(f"launch cwd differs from owned attempt directory: {expected}")
    command = spec["command"]
    if not isinstance(command, list) or not command or not all(isinstance(arg, str) for arg in command):
        raise ValueError("expected exported Java argv")
    if any(spec["environment"].get(key) for key in JAVA_OPTION_ENV) or any(arg == "-Duser.dir" or arg.startswith("-Duser.dir=") for arg in command):
        raise ValueError("fixture forbids Java environment/working-directory overrides")
    for key, expected_value in (("traces.observationFixture", "true"), ("traces.observationTwoClients", str(two_clients).lower())):
        if [arg for arg in command if arg.startswith(f"-D{key}=")] != [f"-D{key}={expected_value}"]:
            raise ValueError("exported observation mode differs from the runner")

    def single_option(key, required):
        options = [i for i, arg in enumerate(command) if arg == key or arg.startswith(key + "=")]
        if len(options) != 1 or command[options[0]] != key or options[0] + 1 >= len(command) or command[options[0] + 1] != required:
            raise ValueError(f"invalid exported {key} for owned fixture")

    def forbid(*keys):
        if any(arg == key or arg.startswith(key + "=") for key in keys for arg in command):
            raise ValueError("fixture launch contains an alternate world/network option")

    if server:
        forbid("--world", "--universe", "--port", "--server", "--gameDir", "--pidFile")
        if [arg for arg in command if arg.startswith("-Dtraces.observationFixtureRoot=")] != [f"-Dtraces.observationFixtureRoot={root}"]:
            raise ValueError("exported server is not bound to this observation root")
    else:
        forbid("--server", "--port", "--quickPlaySingleplayer", "--quickPlayRealms", "--quickPlayPath")
        single_option("--gameDir", str(expected))
        single_option("--quickPlayMultiplayer", f"127.0.0.1:{port}")


def marker_bytes(root, world_name, port):
    return f"traces-observation-v1\n{root.parent.name}\n{world_name}\n{port}\n".encode("ascii")


def require_fresh_world(world):
    if attributes(world) is not None:
        raise ValueError("initial stage refuses existing world, including dangling links")


def filesums(world):
    info = attributes(world)
    if info is None:
        return {}
    if not stat.S_ISDIR(info.st_mode):
        raise ValueError("fixture world is not an owned real directory")
    result = {}
    for path in sorted(world.rglob("*")):
        info = path.lstat()
        if stat.S_ISDIR(info.st_mode):
            continue
        if not stat.S_ISREG(info.st_mode):
            raise ValueError(f"indeterminate or aliased entry in disposable world: {path}")
        if path.name == "session.lock":
            continue
        sha = hashlib.sha256()
        with path.open("rb") as stream:
            for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                sha.update(chunk)
        result[path.relative_to(world).as_posix()] = sha.hexdigest()
    return result


def verify_restart(world, receipt, launch_digest, source_manifest, properties_digest):
    if (receipt.get("status") != "evidence_only" or receipt.get("stage") != "initial" or receipt.get("serverExit") != 0
            or receipt.get("launchSha256") != launch_digest or receipt.get("sourceManifest") != source_manifest
            or receipt.get("afterServerPropertiesSha256") != properties_digest or receipt.get("world") != str(world)):
        raise ValueError("restart requires this attempt's successful initial shutdown and exact launch identity")
    observed = filesums(world)
    if "level.dat" not in observed or receipt.get("afterWorldFiles") != observed:
        raise ValueError("restart world bytes differ from the initial post-stop receipt")
    return observed
