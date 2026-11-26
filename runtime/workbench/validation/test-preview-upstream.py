"""用生产镜像和两个专属临时项目核对预览的实际 TCP 对端。"""
import argparse
import hashlib
import http.client
import ipaddress
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time
import uuid


SETUP = Path(__file__).resolve().parents[1] / "Initialize-Environment.ps1"
SERVICE = """
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json, sys
class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        body = json.dumps(dict(marker=sys.argv[1], peer=self.client_address[0],
                destination=self.connection.getsockname()[0])).encode()
        self.send_response(int(sys.argv[2]))
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)
ThreadingHTTPServer(('0.0.0.0', 4173), Handler).serve_forever()
"""


def run(*args, check=True):
    env = {key: value for key, value in os.environ.items() if key.upper() != "PSMODULEPATH"}
    result = subprocess.run(list(map(str, args)), stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            encoding="utf-8", errors="replace", env=env, timeout=210)
    if check and result.returncode:
        raise RuntimeError(f"{args[:3]} exited {result.returncode}: {result.stderr[-1800:]}")
    return result


def docker(*args):
    return run("docker", *args).stdout.strip()


def inspect(kind, ref):
    return json.loads(docker(kind, "inspect", ref))[0]


def load(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def connection(port, host):
    client = http.client.HTTPConnection("127.0.0.1", port, timeout=8)
    try:
        client.request("GET", "/marker", headers={"Host": host})
        reply = client.getresponse()
        body = reply.read().decode()
        return reply.status, json.loads(body) if reply.status in (201, 202) else body
    finally:
        client.close()


def wait_for(function, timeout=15):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            result = function()
            if result:
                return result
        except (OSError, http.client.HTTPException):
            pass
        time.sleep(.25)
    raise AssertionError(f"timed out waiting for {function}")


def initialize(root, *parameters):
    run("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File",
            SETUP, "-DataDirectory", root, *parameters)


def project(root, project_id, action="Ensure"):
    params = ["-ProjectId", project_id, "-Action", action]
    directory = root / "environments" / project_id
    if action != "Ensure":
        ticket = str(uuid.uuid4())
        (directory / f"maintenance-{ticket}").write_text(action, encoding="ascii")
        params += ["-MaintenanceTicket", ticket]
    initialize(root, *params)
    return load(directory / "environment.json")


def publish(root, settings, host):
    directory = root / "environments" / settings["project"] / ("preview-" + settings["owner"])
    path = directory / "routes.json"
    payload = json.dumps({host: 4173}, separators=(",", ":")).encode()
    temporary = path.with_suffix(".publishing")
    temporary.write_bytes(payload)
    temporary.replace(path)
    digest = hashlib.sha256(payload).hexdigest()
    assert docker("exec", settings["gatewayId"], "/gateway", "reload", digest) == digest
    return directory


def start_service(settings, marker, status):
    docker("exec", "-d", settings["containerId"], "python3", "-c", SERVICE, marker, status)


def endpoint(settings):
    inside = settings["owner"] + "-inside"
    dev = inspect("container", settings["containerId"])["NetworkSettings"]["Networks"][inside]
    gateway = inspect("container", settings["gatewayId"])
    source = gateway["NetworkSettings"]["Networks"][inside]["IPAddress"]
    expected = dev["IPAddress"]
    assert dev["IPAMConfig"]["IPv4Address"] == expected and "dev" in dev["Aliases"]
    assert "DF_PREVIEW_DEV_IP=" + expected in gateway["Config"]["Env"]
    pool = inspect("network", inside)["IPAM"]["Config"][0]
    assert ipaddress.ip_address(expected) in ipaddress.ip_network(pool["Subnet"])
    assert ipaddress.ip_address(expected) not in ipaddress.ip_network(pool["IPRange"])
    return {"destination": expected, "peer": source}


def confirm(settings, host, marker, status, *, port=None, peer=None, gateway_id=None):
    expected = endpoint(settings)
    if peer:
        expected["peer"] = peer
    expected["marker"] = marker
    wait_for(lambda: connection(port or settings["previewPort"], host) == (status, expected))
    probe = docker("exec", gateway_id or settings["gatewayId"], "/gateway", "probe", "4173")
    assert probe == str(status)
    return {"httpStatus": status, "probeStatus": int(probe), **expected}


def unavailable(settings, host):
    status, _ = connection(settings["previewPort"], host)
    probe = run("docker", "exec", settings["gatewayId"], "/gateway", "probe", "4173", check=False)
    assert status == 502 and probe.returncode != 0
    return {"httpStatus": status, "probeExit": probe.returncode}


def dns_outage(root, a, host, marker, routes):
    inside, edge = a["owner"] + "-inside", a["owner"] + "-edge"
    gateway_image = a["images"]["gateway"]
    dev_image = a["images"]["development"]
    target = endpoint(a)["destination"]
    edge_info = inspect("network", edge)
    subnet = ipaddress.ip_network(edge_info["IPAM"]["Config"][0]["Subnet"])
    used = {item["IPv4Address"].split("/")[0] for item in edge_info["Containers"].values()}
    # 此临时网关沿用同一生产镜像，在项目自己的边缘网桥上选择空闲地址。
    edge_ip = next(str(ip) for ip in reversed(list(subnet.hosts())) if str(ip) not in used)
    resolver = root / "offline-resolver.conf"
    resolver.write_text("nameserver 127.0.0.1\noptions attempts:1 timeout:1\n", encoding="ascii")
    mount = f"type=bind,src={resolver},target=/etc/resolv.conf,readonly"
    clone = docker("create", "--network", inside, "--read-only", "--cap-drop", "ALL",
            "--label", "dev.delveforge.installation=" + a["installation"],
            "--label", "dev.delveforge.project=" + a["project"],
            "--add-host", "preview-ingress:" + edge_ip, "--mount", mount,
            "--mount", f"type=bind,src={routes},target=/routes,readonly",
            "--tmpfs", "/run/preview:rw,noexec,nosuid,nodev,mode=0700,uid=65534,gid=65534",
            "--env", "DF_PREVIEW_DEV_IP=" + target, "-p", "127.0.0.1::8080", gateway_image)
    try:
        docker("network", "connect", "--gw-priority", "1", "--ip", edge_ip, edge, clone)
        docker("start", clone)
        address = inspect("container", clone)["NetworkSettings"]["Networks"][inside]["IPAddress"]
        check = """import socket
try: socket.getaddrinfo('dev.', 4173)
except socket.gaierror: print('unavailable')
else: raise SystemExit('DNS unexpectedly available')"""
        # 检查同一网络空间和故障 resolv.conf；所有名称查询只发往测试容器自身。
        assert docker("run", "--rm", "--network", "container:" + clone, "--mount", mount, "--cap-drop", "ALL",
                "--entrypoint", "python3", dev_image, "-c", check) == "unavailable"
        port = int(docker("port", clone, "8080/tcp").split(":")[-1])
        return {"internalAliasLookup": "unavailable", **confirm(a, host, marker, 201,
                port=port, peer=address, gateway_id=clone)}
    finally:
        docker("rm", "-f", clone)


def cleanup(owner, projects):
    assert re.fullmatch(r"df-wb-[a-f0-9]{12}", owner)
    counts = {}
    for key, listing, removal in [("containers", ["ps", "-aq"], ["rm", "-f"]),
            ("networks", ["network", "ls", "-q"], ["network", "rm"]),
            ("volumes", ["volume", "ls", "-q"], ["volume", "rm"])]:
        counts[key] = 0
        for project_id in projects:
            assert str(uuid.UUID(project_id)) == project_id
            filters = ["--filter", "label=dev.delveforge.installation=" + owner,
                    "--filter", "label=dev.delveforge.project=" + project_id]
            for item in docker(*listing, *filters).splitlines():
                docker(*removal, item)
            counts[key] += len(docker(*listing, *filters).splitlines())
    assert not any(counts.values())
    return counts


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--evidence", type=Path, required=True)
    output = parser.parse_args().evidence.resolve()
    project_a, project_b = str(uuid.uuid4()), str(uuid.uuid4())
    marker_a, marker_b = "a-" + uuid.uuid4().hex, "b-" + uuid.uuid4().hex
    host_a, host_b = ["p-" + uuid.uuid4().hex[:24] + ".localhost" for _ in range(2)]
    findings = {}
    with tempfile.TemporaryDirectory(prefix="df-preview-upstream-") as temporary:
        root = Path(temporary).resolve()
        initialize(root)
        catalog = load(root / "runtime-catalog.json")
        try:
            for project_id in (project_a, project_b):
                (root / "projects" / project_id).mkdir(parents=True)
            a, b = project(root, project_a), project(root, project_b)
            assert a["installation"] == b["installation"] == catalog["owner"]
            assert a["images"]["gateway"] == b["images"]["gateway"] == catalog["images"]["gateway"]
            assert endpoint(a)["destination"] != endpoint(b)["destination"]
            routes = publish(root, a, host_a)
            publish(root, b, host_b)
            start_service(a, marker_a, 201)
            start_service(b, marker_b, 202)
            findings["twoProjectsWithSameAlias"] = [
                    confirm(a, host_a, marker_a, 201), confirm(b, host_b, marker_b, 202)]
            findings["dnsOutage"] = dns_outage(root, a, host_a, marker_a, routes)
            print("PASS both same-named Dev endpoints, actual TCP peers and DNS outage", flush=True)

            docker("stop", a["containerId"])
            findings["stoppedDev"] = unavailable(a, host_a)
            confirm(b, host_b, marker_b, 202)
            restarted = project(root, project_a, "Restart")
            assert restarted["containerId"] == a["containerId"] and restarted["previewPort"] == a["previewPort"]
            start_service(restarted, marker_a, 201)
            findings["restart"] = confirm(restarted, host_a, marker_a, 201)
            docker("rm", "-f", restarted["gatewayId"])
            recreated = project(root, project_a)
            assert recreated["gatewayId"] != restarted["gatewayId"] and recreated["previewPort"] == a["previewPort"]
            findings["gatewayRecreated"] = confirm(recreated, host_a, marker_a, 201)
            docker("rm", "-f", recreated["containerId"])
            findings["removedDev"] = unavailable(recreated, host_a)
            confirm(b, host_b, marker_b, 202)
            rebuilt = project(root, project_a, "Rebuild")
            assert rebuilt["containerId"] != a["containerId"] and rebuilt["previewGeneration"] != a["previewGeneration"]
            assert connection(rebuilt["previewPort"], host_a)[0] == 404
            host_new = "p-" + uuid.uuid4().hex[:24] + ".localhost"
            publish(root, rebuilt, host_new)
            start_service(rebuilt, marker_a + "-new", 201)
            findings["freshGeneration"] = confirm(rebuilt, host_new, marker_a + "-new", 201)
            findings["otherProjectAfterAllChanges"] = confirm(b, host_b, marker_b, 202)
            print("PASS stopped and removed Dev, restart, gateway recreation, generation rebuild", flush=True)
        finally:
            findings["remainingDockerResources"] = cleanup(catalog["owner"], (project_a, project_b))
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps({"result": "PASS", "gatewayImage": catalog["images"]["gateway"],
            "checks": findings}, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
