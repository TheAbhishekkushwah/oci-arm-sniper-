#!/usr/bin/env python3
"""
Oracle Cloud Always Free ARM (A1.Flex) capacity sniper — v2.1 (Patched)
"""
from __future__ import annotations

import argparse
import atexit
import base64
import datetime as dt
import html
import json
import logging
import logging.handlers
import os
import random
import signal
import sys
import tempfile
import threading
import time
import urllib.parse
import urllib.request
import uuid
from dataclasses import dataclass
from pathlib import Path

import oci

SHAPE = "VM.Standard.A1.Flex"
FREE_OCPUS = 4.0
FREE_RAM_GB = 24.0
MIN_INTERVAL = 60
MAX_PENALTY = 8

log = logging.getLogger("sniper")
STOP = threading.Event()


@dataclass(frozen=True)
class Tier:
    ocpus: float
    memory_gb: float

    def __str__(self) -> str:
        return f"{self.ocpus:g} OCPU / {self.memory_gb:g}GB"


def parse_tiers(spec: str) -> list[Tier]:
    tiers = []
    for part in spec.split(","):
        o, m = part.strip().split(":")
        tiers.append(Tier(float(o), float(m)))
    if not tiers:
        raise ValueError("No tiers given")
    return tiers


def setup_logging(log_file: str | None) -> None:
    fmt = logging.Formatter("[%(asctime)s] %(message)s", "%Y-%m-%d %H:%M:%S")
    root = logging.getLogger()
    root.setLevel(logging.INFO)
    sh = logging.StreamHandler(sys.stdout)
    sh.setFormatter(fmt)
    root.addHandler(sh)
    if log_file:
        fh = logging.handlers.RotatingFileHandler(log_file, maxBytes=2_000_000, backupCount=3)
        fh.setFormatter(fmt)
        root.addHandler(fh)
    logging.getLogger("oci").setLevel(logging.WARNING)


def fmt_duration(seconds: float) -> str:
    s = int(seconds)
    d, s = divmod(s, 86400)
    h, s = divmod(s, 3600)
    m, _ = divmod(s, 60)
    return (f"{d}d " if d else "") + f"{h}h {m}m"


def acquire_lock(path: str):
    try:
        import fcntl
    except ImportError:
        return None
    fh = open(path, "w")
    try:
        fcntl.flock(fh, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        log.error("Another instance is already running (lock: %s). Exiting.", path)
        sys.exit(1)
    return fh


class Notifier:
    def __init__(self) -> None:
        self.tg_token = os.getenv("TELEGRAM_BOT_TOKEN")
        self.tg_chat = os.getenv("TELEGRAM_CHAT_ID")
        self.discord = os.getenv("DISCORD_WEBHOOK_URL")
        self.ntfy = os.getenv("NTFY_URL")

    @property
    def enabled(self) -> bool:
        return bool((self.tg_token and self.tg_chat) or self.discord or self.ntfy)

    @staticmethod
    def _post(url: str, data: bytes, headers: dict | None = None) -> None:
        req = urllib.request.Request(url, data=data, headers=headers or {})
        urllib.request.urlopen(req, timeout=10).read()

    def send(self, title: str, body: str = "") -> None:
        try:
            if self.tg_token and self.tg_chat:
                text = f"<b>{html.escape(title)}</b>\n{html.escape(body)}"
                data = urllib.parse.urlencode(
                    {"chat_id": self.tg_chat, "text": text, "parse_mode": "HTML"}
                ).encode()
                self._post(f"https://api.telegram.org/bot{self.tg_token}/sendMessage", data)
        except Exception as e:
            log.warning("Telegram alert failed: %s", e)
        try:
            if self.discord:
                data = json.dumps({"content": f"**{title}**\n{body}"}).encode()
                self._post(self.discord, data, {"Content-Type": "application/json"})
        except Exception as e:
            log.warning("Discord alert failed: %s", e)
        try:
            if self.ntfy:
                self._post(self.ntfy, body.encode() or b"-", {"Title": title})
        except Exception as e:
            log.warning("ntfy alert failed: %s", e)


class State:
    def __init__(self, path: str) -> None:
        self.path = Path(path)
        self.data = {
            "started_at": time.time(),
            "sweeps": 0,
            "attempts": 0,
            "misses": {},
            "last_heartbeat": time.time(),
        }
        if self.path.exists():
            try:
                self.data.update(json.loads(self.path.read_text()))
            except Exception:
                log.warning("State file unreadable; starting fresh.")

    def save(self) -> None:
        try:
            self.path.write_text(json.dumps(self.data, indent=2))
        except OSError as e:
            log.warning("Could not save state: %s", e)

    def summary(self) -> str:
        top = sorted(self.data["misses"].items(), key=lambda kv: -kv[1])
        misses = ", ".join(f"{k.split(':')[-1]}={v}" for k, v in top) or "none"
        return (
            f"Running {fmt_duration(time.time() - self.data['started_at'])} | "
            f"sweeps={self.data['sweeps']} attempts={self.data['attempts']} | "
            f"capacity misses: {misses}"
        )


def get_oci_config(custom_path: str | None) -> dict:
    if os.getenv("OCI_USER_ID") and os.getenv("OCI_PRIVATE_KEY"):
        key = os.environ["OCI_PRIVATE_KEY"].replace("\\n", "\n")
        fd, key_path = tempfile.mkstemp(suffix=".pem")
        atexit.register(lambda p=key_path: os.path.exists(p) and os.remove(p))
        with os.fdopen(fd, "w") as f:
            f.write(key)
        config = {
            "user": os.environ["OCI_USER_ID"].strip(),
            "fingerprint": os.environ["OCI_FINGERPRINT"].strip(),
            "tenancy": os.environ["OCI_TENANCY_ID"].strip(),
            "region": os.environ["OCI_REGION"].strip(),
            "key_file": key_path,
        }
        if os.getenv("OCI_KEY_PASSPHRASE"):
            config["pass_phrase"] = os.environ["OCI_KEY_PASSPHRASE"]
    else:
        path = str(Path(custom_path).expanduser()) if custom_path else str(Path.home() / ".oci" / "config")
        config = oci.config.from_file(path, "DEFAULT")
    oci.config.validate_config(config)
    return config


def fetch_instances(compute, compartment_id: str) -> list:
    return oci.pagination.list_call_get_all_results(
        compute.list_instances, compartment_id=compartment_id
    ).data


def alive(inst) -> bool:
    return inst.lifecycle_state not in ("TERMINATED", "TERMINATING")


def find_existing(instances: list, name: str):
    return next((i for i in instances if alive(i) and i.display_name == name), None)


def arm_usage(instances: list) -> tuple[float, float]:
    arm = [i for i in instances if alive(i) and "A1.Flex" in (i.shape or "") and i.shape_config]
    return (
        sum(i.shape_config.ocpus or 0.0 for i in arm),
        sum(i.shape_config.memory_in_gbs or 0.0 for i in arm),
    )


def tier_fits(instances: list, tier: Tier) -> bool:
    used_o, used_m = arm_usage(instances)
    return used_o + tier.ocpus <= FREE_OCPUS and used_m + tier.memory_gb <= FREE_RAM_GB


def find_public_subnet(network, compartment_id: str) -> str:
    vcns = oci.pagination.list_call_get_all_results(network.list_vcns, compartment_id=compartment_id).data
    for vcn in vcns:
        if vcn.lifecycle_state != "AVAILABLE":
            continue
        subnets = oci.pagination.list_call_get_all_results(
            network.list_subnets, compartment_id=compartment_id, vcn_id=vcn.id
        ).data
        for sn in subnets:
            if sn.lifecycle_state == "AVAILABLE" and not sn.prohibit_public_ip_on_vnic:
                return sn.id
    raise RuntimeError(
        "No public subnet found. In Oracle Console go to Networking > Virtual cloud networks > "
        "Start VCN Wizard > 'Create VCN with Internet Connectivity'."
    )


def find_latest_ubuntu(compute, compartment_id: str) -> str:
    images = compute.list_images(
        compartment_id=compartment_id,
        operating_system="Canonical Ubuntu",
        shape=SHAPE,
        sort_by="TIMECREATED",
        sort_order="DESC",
    ).data
    images = [
        i for i in images
        if "minimal" not in i.display_name.lower() and "aarch64" in i.display_name.lower()
    ]
    for version in ("24.04", "22.04"):
        for img in images:
            if version in img.display_name:
                return img.id
    if images:
        return images[0]
    raise RuntimeError("No aarch64 Ubuntu image found for this shape in the region.")


def get_ssh_key() -> str:
    if os.getenv("OCI_SSH_PUBLIC_KEY"):
        return os.environ["OCI_SSH_PUBLIC_KEY"].strip()
    for p in (Path.home() / ".ssh/id_ed25519.pub", Path.home() / ".ssh/id_rsa.pub", Path("oci_instance_key.pub")):
        if p.exists():
            return p.read_text().strip()
    raise RuntimeError("No SSH public key found. Set OCI_SSH_PUBLIC_KEY or generate a key.")


def classify(e: oci.exceptions.ServiceError) -> str:
    msg = (e.message or "").lower()
    code = str(e.code)
    if code in ("OutOfCapacity", "OutOfHostCapacity") or (e.status == 500 and "capacity" in msg):
        return "capacity"
    if e.status == 429 or code == "TooManyRequests":
        return "rate"
    if e.status in (401, 403, 404) or code in ("NotAuthenticated", "NotAuthorizedOrNotFound", "InvalidParameter"):
        return "fatal"
    return "transient"


def wait_for_ip(compute, network, compartment_id: str, instance_id: str) -> str:
    try:
        oci.wait_until(
            compute, compute.get_instance(instance_id), "lifecycle_state", "RUNNING", max_wait_seconds=600
        )
    except Exception as e:
        log.warning("Instance not RUNNING yet (%s); looking for IP anyway.", e)
    for _ in range(12):
        vnics = compute.list_vnic_attachments(compartment_id=compartment_id, instance_id=instance_id).data
        vnics = [v for v in vnics if v.lifecycle_state == "ATTACHED"]
        if vnics:
            ip = network.get_vnic(vnics[0].vnic_id).data.public_ip
            if ip:
                return ip
        time.sleep(5)
    return "check console"


SYSTEMD_UNIT = """[Unit]
Description=OCI ARM capacity sniper
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
WorkingDirectory={cwd}
ExecStart={python} {script} --tiers 4:24,2:12 --fallback-after 100
Restart=on-failure
RestartSec=30
# EnvironmentFile=/etc/oci-sniper.env

[Install]
WantedBy=multi-user.target
"""


def parse_args() -> argparse.Namespace:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--config", default=None, help="Path to OCI config file")
    p.add_argument("--tiers", default=os.getenv("OCI_TIERS", "4:24"),
                   help="Comma list of ocpus:memoryGB, biggest first (default 4:24)")
    p.add_argument("--fallback-after", type=int, default=int(os.getenv("OCI_FALLBACK_AFTER", "0")),
                   help="Unlock one more (smaller) tier every N sweeps; 0 = only first tier")
    p.add_argument("--once", action="store_true", help="Single sweep then exit (cron / CI)")
    p.add_argument("--interval", type=int, default=300, help="Seconds between sweeps")
    p.add_argument("--jitter", type=int, default=30, help="Random +/- seconds on the interval")
    p.add_argument("--heartbeat-hours", type=float, default=12, help="Status notification period; 0 = off")
    p.add_argument("--user-data", default=os.getenv("OCI_USER_DATA_FILE"), help="cloud-init file")
    p.add_argument("--display-name", default=os.getenv("OCI_DISPLAY_NAME", "oracle-arm-1"))
    p.add_argument("--boot-volume-gb", type=int, default=int(os.getenv("OCI_BOOT_VOLUME_GB", "50")))
    p.add_argument("--log-file", default=os.getenv("OCI_LOG_FILE"))
    p.add_argument("--state-file", default=os.getenv("OCI_STATE_FILE", ".oci_sniper_state.json"))
    p.add_argument("--check", action="store_true", help="Validate config and print the plan, then exit")
    p.add_argument("--print-systemd", action="store_true", help="Print a systemd unit and exit")
    return p.parse_args()


def main() -> int:
    args = parse_args()

    if args.print_systemd:
        print(SYSTEMD_UNIT.format(cwd=os.getcwd(), python=sys.executable, script=os.path.abspath(__file__)))
        return 0

    setup_logging(args.log_file)
    signal.signal(signal.SIGINT, lambda *_: STOP.set())
    signal.signal(signal.SIGTERM, lambda *_: STOP.set())

    tiers = parse_tiers(args.tiers)
    notifier = Notifier()

    config = get_oci_config(args.config)
    compartment_id = os.getenv("OCI_COMPARTMENT_ID", config["tenancy"]).strip()
    identity = oci.identity.IdentityClient(config)
    network = oci.core.VirtualNetworkClient(config)
    compute = oci.core.ComputeClient(config)

    ads = [ad.name for ad in identity.list_availability_domains(compartment_id).data]
    subnet_id = os.getenv("OCI_SUBNET_ID") or find_public_subnet(network, compartment_id)
    image_id = os.getenv("OCI_IMAGE_ID") or find_latest_ubuntu(compute, compartment_id)
    ssh_key = get_ssh_key()

    metadata = {"ssh_authorized_keys": ssh_key}
    if args.user_data:
        metadata["user_data"] = base64.b64encode(Path(args.user_data).read_bytes()).decode()

    log.info("Region %s | ADs: %s", config["region"], ads)
    log.info("Tiers: %s | fallback-after: %s sweeps", " -> ".join(map(str, tiers)), args.fallback_after or "off")
    log.info("Subnet: %s", subnet_id)
    log.info("Image:  %s", image_id)

    if args.check:
        instances = fetch_instances(compute, compartment_id)
        used_o, used_m = arm_usage(instances)
        log.info("ARM already in use: %g OCPU / %g GB", used_o, used_m)
        for t in tiers:
            log.info("  tier %s fits free limits: %s", t, tier_fits(instances, t))
        log.info("Notifications configured: %s", notifier.enabled)
        log.info("Check OK.")
        return 0

    lock = acquire_lock("/tmp/oci_arm_sniper.lock")
    state = State(args.state_file)
    if not args.once:
        notifier.send("Sniper started", f"{config['region']} | {' -> '.join(map(str, tiers))}")

    penalty = 1
    unknown_errors = 0

    while not STOP.is_set():
        state.data["sweeps"] += 1
        total_sweeps = state.data["sweeps"]

        try:
            instances = fetch_instances(compute, compartment_id)
        except oci.exceptions.ServiceError as e:
            if classify(e) == "fatal":
                log.error("Fatal OCI error (%s - %s): %s", e.status, e.code, e.message)
                notifier.send("Sniper stopped (fatal)", f"{e.status} {e.code}: {e.message}")
                return 1
            log.warning("Could not list instances (%s). Will retry.", e.code)
            instances = None
        except Exception as e:
            log.warning("Network problem listing instances: %s", e)
            instances = None

        if instances is not None:
            existing = find_existing(instances, args.display_name)
            if existing:
                log.info("Instance '%s' already exists (%s). Done.", existing.display_name, existing.lifecycle_state)
                notifier.send("Instance already exists", f"{existing.display_name} ({existing.lifecycle_state})")
                return 0

        unlocked = 1 + (total_sweeps - 1) // args.fallback_after if args.fallback_after else 1
        active = tiers[: min(unlocked, len(tiers))]
        hit_rate_limit = False

        for ad in ads:
            if STOP.is_set():
                break
            for tier in active:
                if instances is not None and not tier_fits(instances, tier):
                    log.info("Skipping %s: would exceed Always Free ARM limits.", tier)
                    continue

                log.info("Trying %s in %s (sweep #%d) ...", tier, ad, total_sweeps)
                state.data["attempts"] += 1
                try:
                    details = oci.core.models.LaunchInstanceDetails(
                        compartment_id=compartment_id,
                        availability_domain=ad,
                        display_name=args.display_name,
                        shape=SHAPE,
                        shape_config=oci.core.models.LaunchInstanceShapeConfigDetails(
                            ocpus=tier.ocpus, memory_in_gbs=tier.memory_gb
                        ),
                        create_vnic_details=oci.core.models.CreateVnicDetails(
                            subnet_id=subnet_id, assign_public_ip=True
                        ),
                        metadata=metadata,
                        source_details=oci.core.models.InstanceSourceViaImageDetails(
                            image_id=image_id, boot_volume_size_in_gbs=args.boot_volume_gb
                        ),
                    )
                    resp = compute.launch_instance(
                        details,
                        opc_retry_token=str(uuid.uuid4()),
                        retry_strategy=oci.retry.NoneRetryStrategy(),
                    )
                    inst = resp.data
                    log.info("SUCCESS! Launched %s in %s (%s). Waiting for IP...", inst.display_name, ad, tier)
                    ip = wait_for_ip(compute, network, compartment_id, inst.id)
                    body = f"Region: {config['region']}\nAD: {ad}\nSpecs: {tier}\nIP: {ip}"
                    log.info("\n%s", body)
                    notifier.send("Oracle ARM VPS created!", body)
                    state.save()
                    return 0

                except oci.exceptions.ServiceError as e:
                    kind = classify(e)
                    if kind == "capacity":
                        log.info("Out of capacity in %s (%s).", ad, tier)
                        state.data["misses"][ad] = state.data["misses"].get(ad, 0) + 1
                        unknown_errors = 0
                    elif kind == "rate":
                        log.warning("Rate limited (429).")
                        hit_rate_limit = True
                        break
                    elif kind == "fatal":
                        log.error("Fatal OCI error (%s - %s): %s", e.status, e.code, e.message)
                        notifier.send("Sniper stopped (fatal)", f"{e.status} {e.code}: {e.message}")
                        state.save()
                        return 1
                    else:
                        log.warning("Transient OCI error (%s - %s): %s", e.status, e.code, e.message)
                except Exception as e:
                    unknown_errors += 1
                    log.warning("Unexpected error (%d in a row): %s", unknown_errors, e)
                    if unknown_errors >= 10:
                        notifier.send("Sniper stopped", f"10 consecutive unexpected errors: {e}")
                        state.save()
                        return 1

                if STOP.wait(3):
                    break
            if hit_rate_limit:
                break

        penalty = min(penalty * 2, MAX_PENALTY) if hit_rate_limit else 1
        state.save()

        hb = args.heartbeat_hours * 3600
        if hb and time.time() - state.data["last_heartbeat"] >= hb:
            notifier.send("Sniper heartbeat", state.summary())
            state.data["last_heartbeat"] = time.time()
            state.save()

        if args.once:
            log.info("Single sweep completed. Exiting (--once).")
            return 0

        sleep_time = args.interval + random.randint(-args.jitter, args.jitter)
        log.info("Waiting %d seconds...", sleep_time)
        time.sleep(sleep_time)

    return 0


if __name__ == "__main__":
    sys.exit(main())
