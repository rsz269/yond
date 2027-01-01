"""
The daemon's own certificate. Nobody vouches for it; instead the pairing link carries its fingerprint, and the
app accepts that certificate and no other. This works for any address, without a domain name.
"""

import hashlib
import ssl
import subprocess
from pathlib import Path


def ensure_certificate(home: Path) -> tuple[Path, Path]:
    cert, key = home / "cert.pem", home / "key.pem"
    if not (cert.exists() and key.exists()):
        command = ["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-noenc"]
        command += ["-days", "36500", "-subj", "/CN=yondd", "-keyout", str(key), "-out", str(cert)]
        try:
            subprocess.run(command, check=True, capture_output=True, text=True)
        except FileNotFoundError:
            raise SystemExit("yondd needs the openssl command to create its certificate.") from None
        except subprocess.CalledProcessError as exc:
            raise SystemExit(f"openssl could not create a certificate:\n{exc.stderr}") from None
        key.chmod(0o600)
    return cert, key


def fingerprint(cert: Path) -> str:
    """SHA-256 of the certificate, in hex."""
    return hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert.read_text())).hexdigest()


def server_context(cert: Path, key: Path) -> ssl.SSLContext:
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2  # Android got 1.3 in version 10
    context.load_cert_chain(cert, key)
    return context
