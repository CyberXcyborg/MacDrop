#!/usr/bin/python3
"""MacDrop relay: lets this Mac's own AirDrop talk to one paired Android phone.

macOS only uses AirDrop on its private interface awdl0. This script offers the phone there, to this Mac only,
and passes the still encrypted AirDrop traffic to the phone over normal Wi-Fi. It opens no port to the network.

  python3 relay.py install     start now and at every login
  python3 relay.py uninstall   stop and remove everything
  python3 relay.py code        show the pairing code
  python3 relay.py status      show the last log lines
"""
import hashlib, hmac, os, plistlib, re, secrets, select, shutil, socket, ssl, struct, subprocess, sys, threading, time

HOME = os.path.expanduser("~/Library/Application Support/MacDrop")
CODE, LAST, LOG = (os.path.join(HOME, n) for n in ("code", "last-phone", "relay.log"))
LABEL = "local.macdrop.relay"
AGENT = os.path.expanduser("~/Library/LaunchAgents/%s.plist" % LABEL)
IFACE = "awdl0"
SO_RECV_ANYIF = 0x1104  # without it macOS drops incoming packets on awdl0
PING = 15


def log(*a):
    print(time.strftime("%F %T"), *a, flush=True)


def awdl_address():
    out = subprocess.run(["/sbin/ifconfig", IFACE], capture_output=True, text=True).stdout
    m = re.search(r"inet6 (fe80::[0-9a-f:]+)%", out)
    return m.group(1) if m else None


def read_exact(s, n):
    data = b""
    while len(data) < n:
        part = s.recv(n - len(data))
        if not part:
            raise OSError("phone closed the connection")
        data += part
    return data


def dial(phone, key, role):
    """Opens a connection to the phone and proves on both sides that the pairing code matches."""
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE  # the certificate is checked by the proof below
    raw = socket.create_connection(phone, timeout=5)
    try:
        raw.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        s = ctx.wrap_socket(raw)
        cert = hashlib.sha256(s.getpeercert(True)).digest()
        mine = secrets.token_bytes(16)
        s.sendall(b"MDR1" + role + mine)
        answer = read_exact(s, 48)

        def proof(side):
            return hmac.new(key, side + role + mine + answer[:16] + cert, hashlib.sha256).digest()
        if not hmac.compare_digest(answer[16:], proof(b"P")):
            raise PermissionError("pairing code does not match")
        s.sendall(proof(b"R"))
        return s
    except BaseException:
        raw.close()
        raise


def pump(phone, mac):
    """Copies both ways until one side ends. One thread only: a TLS connection must not be used by two at once."""
    phone.setblocking(False)
    mac.setblocking(False)
    other = {phone: mac, mac: phone}
    held = {phone: b"", mac: b""}  # data waiting to be written to this socket
    ended = None
    try:
        while True:
            moved = False
            for s in (phone, mac):
                if not held[other[s]] and ended is None:
                    try:
                        data = s.recv(65536)
                        held[other[s]] = data
                        moved = True
                        if not data:
                            ended = s
                    except (BlockingIOError, ssl.SSLWantReadError, ssl.SSLWantWriteError):
                        pass
                if held[s]:
                    try:
                        held[s] = held[s][s.send(held[s]):]
                        moved = True
                    except (BlockingIOError, ssl.SSLWantReadError, ssl.SSLWantWriteError):
                        pass
            if ended and not held[other[ended]]:
                return
            if not moved:
                readable = [s for s in (phone, mac) if ended is None and not held[other[s]]]
                ready = select.select(readable, [s for s in (phone, mac) if held[s]], [], 600)
                if not any(ready):
                    return
    except OSError:
        pass
    finally:
        phone.close()
        mac.close()


def airdrop_ports():
    """Ports of macOS's own AirDrop receiver. Empty while receiving is off."""
    out = subprocess.run(["/usr/sbin/lsof", "-nP", "-a", "-c", "sharingd", "-iTCP", "-sTCP:LISTEN", "-Fn"],
                         capture_output=True, text=True).stdout
    ports = re.findall(r"^n.*:(\d+)$", out, re.M)
    return [int(p) for p in dict.fromkeys(ports)]


def connect_airdrop():
    """macOS starts its receiver a moment after the phone's Bluetooth signal, so keep trying for a while."""
    end = time.time() + 15
    while time.time() < end:
        s = try_airdrop()
        if s:
            return s
        time.sleep(0.5)
    return None


def try_airdrop():
    addr = awdl_address()
    for port in airdrop_ports() if addr else []:
        s = socket.socket(socket.AF_INET6, socket.SOCK_STREAM)
        s.setsockopt(socket.SOL_SOCKET, SO_RECV_ANYIF, 1)
        s.settimeout(5)
        try:
            s.connect((addr, port, 0, socket.if_nametoindex(IFACE)))
            return s
        except OSError as e:
            log("AirDrop port", port, "refused:", e)
            s.close()
    return None


def find_phones():
    """Addresses to try: the last one that worked, then everything that announces itself."""
    try:
        with open(LAST) as f:
            host, port = f.read().split()
            yield host, int(port)
    except (OSError, ValueError):
        pass
    for name in dns_sd(["-B", "_macdrop._tcp", "local"], r"Add .*_macdrop\._tcp\.\s+(.+)$", 3):
        for host, port in dns_sd(["-L", name, "_macdrop._tcp", "local"], r"can be reached at (\S+?)\.?:(\d+)", 3):
            try:
                for info in socket.getaddrinfo(host, int(port), socket.AF_INET, socket.SOCK_STREAM):
                    yield info[4]
            except OSError:
                pass


def dns_sd(args, pattern, seconds):
    p = subprocess.Popen(["/usr/bin/dns-sd"] + args, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
    threading.Timer(seconds, p.kill).start()
    return list(dict.fromkeys(m.group(1) if m.re.groups == 1 else m.groups()
                              for m in (re.search(pattern, line.rstrip()) for line in p.stdout) if m))


class Session:
    def __init__(self, phone, key):
        self.phone, self.key = phone, key
        self.control = dial(phone, key, b"C")
        self.lock = threading.Lock()

    def send(self, line):
        with self.lock:
            self.control.sendall(line.encode() + b"\n")

    def run(self):
        mac_name = subprocess.run(["/usr/sbin/scutil", "--get", "ComputerName"], capture_output=True, text=True).stdout.strip()
        listener = socket.socket(socket.AF_INET6, socket.SOCK_STREAM)
        listener.setsockopt(socket.SOL_SOCKET, SO_RECV_ANYIF, 1)
        listener.bind(("::", 0))
        listener.listen(8)
        advert = subprocess.Popen(
            ["/usr/bin/dns-sd", "-i", IFACE, "-R", secrets.token_hex(6), "_airdrop._tcp", "local",
             str(listener.getsockname()[1]), "flags=137"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        threading.Thread(target=self.accept, args=(listener,), daemon=True).start()
        threading.Thread(target=self.ping, args=(advert,), daemon=True).start()
        try:
            self.send("MAC " + (mac_name or "Mac"))
            buf, heard = b"", time.time()
            while time.time() - heard < PING * 3:
                if not self.control.pending() and not select.select([self.control], [], [], 1)[0]:
                    continue
                try:
                    with self.lock:
                        data = self.control.recv(4096)
                except socket.timeout:
                    continue
                if not data:
                    return
                heard = time.time()
                buf += data
                while b"\n" in buf:
                    line, buf = buf.split(b"\n", 1)
                    m = re.match(rb"OPEN (\d{1,9})$", line)
                    if m:
                        threading.Thread(target=self.to_mac, args=(int(m.group(1)),), daemon=True).start()
        finally:
            advert.kill()
            advert.wait()
            listener.close()
            self.control.close()

    def ping(self, advert):
        try:
            while advert.poll() is None:
                self.send("PING")
                time.sleep(PING)
        except OSError:
            pass
        self.drop()

    def drop(self):
        """Ends run(), so the relay looks for the phone again."""
        try:
            socket.socket.shutdown(self.control, socket.SHUT_RDWR)
        except OSError:
            pass

    def accept(self, listener):
        while True:
            try:
                mac, peer = listener.accept()
            except OSError:
                return
            # Only this Mac may use the relay: a local connection has the same address on both ends.
            if peer[0].split("%")[0] != mac.getsockname()[0].split("%")[0]:
                mac.close()
                continue
            threading.Thread(target=self.to_phone, args=(mac,), daemon=True).start()

    def to_phone(self, mac):
        try:
            phone = dial(self.phone, self.key, b"M")
        except OSError as e:
            log("phone not reachable, reconnecting:", e)
            mac.close()
            self.drop()
            return
        pump(phone, mac)

    def to_mac(self, number):
        try:
            mac = connect_airdrop()
            if mac is None:
                self.send("FAIL %d Turn on AirDrop for Everyone on your Mac" % number)
                return
            phone = dial(self.phone, self.key, b"D")
            phone.sendall(struct.pack(">I", number))
            pump(phone, mac)
        except OSError as e:
            log("sending to the Mac failed:", e)


def run():
    with open(CODE) as f:
        key = f.read().strip().encode()
    said = None
    while True:
        why = "phone not found"
        for phone in find_phones():
            try:
                session = Session(phone, key)
            except OSError as e:
                why = "%s: %s" % (phone[0], e)
                continue
            log("connected to phone", phone[0])
            said = None
            with open(LAST, "w") as f:
                f.write("%s %d" % (phone[0], phone[1]))
            try:
                session.run()
            except OSError as e:
                log("connection lost:", e)
            why = "disconnected"
            break
        if why != said:
            log(why)
            said = why
        time.sleep(3)


def code():
    with open(CODE) as f:
        c = f.read().strip()
    print("Pairing code:", "-".join(c[i:i + 5] for i in range(0, 20, 5)))


def install():
    os.makedirs(HOME, mode=0o700, exist_ok=True)
    if not os.path.exists(CODE):
        with open(os.open(CODE, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as f:
            f.write("".join(secrets.choice("ABCDEFGHIJKLMNOPQRSTUVWXYZ234567") for _ in range(20)))
    target = os.path.join(HOME, "relay.py")
    shutil.copyfile(os.path.abspath(__file__), target)
    os.makedirs(os.path.dirname(AGENT), exist_ok=True)
    with open(AGENT, "wb") as f:
        plistlib.dump({"Label": LABEL, "ProgramArguments": ["/usr/bin/python3", target, "run"], "RunAtLoad": True,
                       "KeepAlive": True, "StandardOutPath": LOG, "StandardErrorPath": LOG}, f)
    domain = "gui/%d" % os.getuid()
    subprocess.run(["/bin/launchctl", "bootout", domain + "/" + LABEL], stderr=subprocess.DEVNULL)
    time.sleep(1)
    subprocess.run(["/bin/launchctl", "bootstrap", domain, AGENT], check=True)
    print("The relay is running.")
    code()


def uninstall():
    subprocess.run(["/bin/launchctl", "bootout", "gui/%d/%s" % (os.getuid(), LABEL)], stderr=subprocess.DEVNULL)
    if os.path.exists(AGENT):
        os.remove(AGENT)
    shutil.rmtree(HOME, ignore_errors=True)
    print("The relay is removed.")


def status():
    r = subprocess.run(["/bin/launchctl", "print", "gui/%d/%s" % (os.getuid(), LABEL)], capture_output=True)
    print("running" if r.returncode == 0 else "not installed")
    if os.path.exists(LOG):
        with open(LOG) as f:
            print("".join(f.readlines()[-10:]), end="")


if __name__ == "__main__":
    commands = {"install": install, "uninstall": uninstall, "code": code, "status": status, "run": run}
    if len(sys.argv) != 2 or sys.argv[1] not in commands:
        sys.exit(__doc__)
    commands[sys.argv[1]]()
