#!/usr/bin/env python3
"""Serve loopback HTTPS over SSM tunnels; never opens public ingress or stops AWS compute."""
from __future__ import annotations

import argparse
from contextlib import ExitStack
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import shutil
import signal
import socket
import ssl
import subprocess
import threading
import time

from operations import Aws, OperationError, emit_error, load_outputs, require
from lifecycle import validate_outputs, verify_maintenance


_HOP_HEADERS = {"connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailer", "transfer-encoding", "upgrade"}


def _handler(upstream_port):
    class Proxy(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_):
            # Payment URLs and request bodies must not enter access logs.
            pass

        def _proxy(self):
            self.close_connection = True
            lengths = self.headers.get_all("Content-Length", [])
            if self.headers.get("Transfer-Encoding") or len(lengths) > 1:
                self.send_error(400, "Ambiguous or unsupported request framing")
                return
            try:
                remaining = int(lengths[0]) if lengths else 0
                if remaining < 0:
                    raise ValueError
            except ValueError:
                self.send_error(400, "Invalid content length")
                return
            connection = HTTPConnection("127.0.0.1", upstream_port, timeout=30)
            started = False
            try:
                connection.putrequest(self.command, self.path, skip_host=True, skip_accept_encoding=True)
                excluded = _HOP_HEADERS | {h.strip().lower() for h in self.headers.get("Connection", "").split(",")}
                for key, value in self.headers.items():
                    if key.lower() not in excluded:
                        connection.putheader(key, value)
                connection.putheader("Connection", "close")
                connection.endheaders()
                while remaining:
                    block = self.rfile.read(min(65536, remaining))
                    if not block:
                        raise OSError("incomplete request")
                    connection.send(block)
                    remaining -= len(block)
                response = connection.getresponse()
                self.send_response(response.status, response.reason)
                response_excluded = _HOP_HEADERS | {h.strip().lower() for h in (response.getheader("Connection") or "").split(",")}
                for key, value in response.getheaders():
                    if key.lower() not in response_excluded:
                        self.send_header(key, value)
                self.send_header("Connection", "close")
                self.end_headers()
                started = True
                if self.command != "HEAD":
                    while block := response.read(65536):
                        self.wfile.write(block)
            except (OSError, ValueError):
                if not started:
                    self.send_error(502, "Private SSM upstream unavailable")
            finally:
                connection.close()

        do_GET = do_POST = do_PUT = do_PATCH = do_DELETE = do_HEAD = do_OPTIONS = _proxy

    return Proxy


def _certificate(directory):
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    require(directory.is_dir() and not directory.is_symlink() and directory.stat().st_mode & 0o077 == 0,
            "SSM access directory must be private (0700), not a symlink")
    cert, key = directory / "localhost.pem", directory / "localhost.key"
    require(not cert.exists() and not key.exists(), "SSM TLS files already exist; select a new private access directory")
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-sha256", "-nodes", "-days", "8",
                    "-subj", "/CN=localhost", "-addext", "subjectAltName=DNS:localhost,IP:127.0.0.1",
                    "-keyout", str(key), "-out", str(cert)], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    key.chmod(0o600)
    cert.chmod(0o600)
    return cert, key


def _serve(upstream_port, local_port, cert, key):
    server = ThreadingHTTPServer(("127.0.0.1", local_port), _handler(upstream_port))
    server.daemon_threads = True
    try:
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.minimum_version = ssl.TLSVersion.TLSv1_2
        context.load_cert_chain(cert, key)
        server.socket = context.wrap_socket(server.socket, server_side=True)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        return server, thread
    except BaseException:
        server.server_close()
        raise


def _stop_server(server, thread):
    server.shutdown()
    server.server_close()
    thread.join(timeout=5)


def _stop_session(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)


def _wait_tunnel(process, port):
    deadline = time.monotonic() + 60
    while time.monotonic() < deadline:
        require(process.poll() is None, "SSM forwarding session exited before readiness; inspect the private session log")
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=0.2):
                return
        except OSError:
            time.sleep(0.2)
    raise OperationError("SSM forwarding port did not become ready")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--outputs", required=True)
    parser.add_argument("--profile")
    parser.add_argument("--directory", required=True, help="new private directory for local TLS and SSM logs")
    parser.add_argument("--hours", type=int, default=4, help="local access duration only; AWS stop is separate")
    args = parser.parse_args()
    os.umask(0o077)
    try:
        require(1 <= args.hours <= 168, "local access duration must be 1..168 hours")
        require(shutil.which("session-manager-plugin") is not None, "install the official AWS Session Manager plugin before opening SSM access")
        require(shutil.which("openssl") is not None, "openssl is required for local HTTPS")
        outputs = load_outputs(args.outputs)
        validate_outputs(outputs)
        require(outputs.get("access_mode") in ("ssm","cloudfront","api_gateway"), "ssm-access requires access_mode=ssm, cloudfront, or api_gateway; public mode is not accepted")
        aws = Aws(args.profile, outputs["aws_account_id"], outputs["region"])
        aws.verify_identity()
        verify_maintenance(aws, outputs, True)
        edge = outputs["edge"]
        target = edge.get("ssm_target_instance_id")
        require(target == outputs["hosts"]["d"]["instance_id"], "SSM target must be the verified Kafka D instance")
        hosts = edge.get("ssm_remote_hosts", {})
        require(hosts == {"gateway": "gateway-service.ecommerce.internal", "simulator": "payment-service.ecommerce.internal"},
                "SSM remote hosts must be the deployment's private service names")
        directory = Path(args.directory).absolute()
        cert, key = _certificate(directory)
        stop = threading.Event()
        for sig in (signal.SIGINT, signal.SIGTERM):
            signal.signal(sig, lambda *_: stop.set())
        sessions = []
        with ExitStack() as stack:
            tunnels=(("gateway",8081,19081,8443),("simulator",8089,19089,8444)) if outputs["access_mode"]=="ssm" else (("simulator",8089,19089,8444),)
            for name, remote_port, tunnel_port, https_port in tunnels:
                with socket.socket() as probe:
                    probe.bind(("127.0.0.1", tunnel_port))
                log = stack.enter_context((directory / f"{name}-ssm.log").open("xb"))
                command = ["aws", "--region", outputs["region"]]
                if args.profile:
                    command += ["--profile", args.profile]
                command += ["ssm", "start-session", "--target", target,
                            "--document-name", "AWS-StartPortForwardingSessionToRemoteHost", "--parameters",
                            json.dumps({"host": [hosts[name]], "portNumber": [str(remote_port)], "localPortNumber": [str(tunnel_port)]})]
                session = subprocess.Popen(command, stdin=subprocess.DEVNULL, stdout=log, stderr=log)
                stack.callback(_stop_session, session)
                sessions.append(session)
                _wait_tunnel(session, tunnel_port)
                server, thread = _serve(tunnel_port, https_port, cert, key)
                stack.callback(_stop_server, server, thread)
            if outputs["access_mode"]=="cloudfront":
                print(f"CloudFront public API {edge['api_origin']} ; public payment {edge['pay_origin']} ; private simulator proof https://localhost:8444 ; CA {cert}",flush=True)
                print("No Gateway tunnel is opened: CloudFront viewer-IP trust must be tested through the public API. Closing access does NOT stop AWS resources.",flush=True)
            elif outputs["access_mode"]=="api_gateway":
                print(f"API Gateway public API {edge['api_origin']} ; public payment {edge['pay_origin']} ; private simulator proof https://localhost:8444 ; CA {cert}",flush=True)
                print("No Gateway tunnel is opened: API Gateway client-IP trust must be tested through the public API. Closing access does NOT stop AWS resources.",flush=True)
            else:
                print(f"Private HTTPS ready: API https://localhost:8443 ; payment https://localhost:8444 ; CA {cert}", flush=True)
                print("Trust only this local certificate explicitly (curl --cacert); no frontend is deployed. Closing access does NOT stop ECS/EC2/RDS.", flush=True)
            deadline = time.monotonic() + args.hours * 3600
            while not stop.wait(1):
                require(all(p.poll() is None for p in sessions), "SSM session ended; closing local access")
                if time.monotonic() >= deadline:
                    break
        return 0
    except Exception as exc:
        return emit_error(exc)


if __name__ == "__main__":
    raise SystemExit(main())
