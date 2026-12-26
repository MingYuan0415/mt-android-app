"""Create disposable Device Link HTTPS fixture assets. Run with Python cryptography."""

import argparse
from datetime import datetime, timedelta, timezone
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID


HOST = "bench.microtech.test"
NOW = datetime.now(timezone.utc)


def issue(name, authority=None, expired=False):
    key = ec.generate_private_key(ec.SECP256R1())
    subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, name)])
    issuer, signer = (authority[0].subject, authority[1]) if authority else (subject, key)
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(issuer)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(NOW - timedelta(days=3))
        .not_valid_after(NOW + timedelta(days=-1 if expired else 30))
        .add_extension(x509.BasicConstraints(ca=authority is None, path_length=None), critical=True)
        .add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), critical=False)
        .add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(signer.public_key()), critical=False)
    )
    if authority:
        cert = cert.add_extension(x509.SubjectAlternativeName([x509.DNSName(name)]), critical=False)
        cert = cert.add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]), critical=False)
    return cert.sign(signer, hashes.SHA256()), key


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("firmware_build", type=Path)
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[2] / "app/build/network-fixture"
    assets.mkdir(parents=True, exist_ok=True)
    root = issue("MicroTech diagnostic root")
    (args.firmware_build / "p4-ca.pem").write_bytes(root[0].public_bytes(serialization.Encoding.PEM))
    for kind, (cert, key) in {
        "valid": issue(HOST, root),
        "wrong": issue("different.microtech.test", root),
        "expired": issue(HOST, root, expired=True),
        "untrusted": issue(HOST, issue("Untrusted diagnostic root")),
    }.items():
        (assets / f"{kind}.cer").write_bytes(cert.public_bytes(serialization.Encoding.DER))
        (assets / f"{kind}.pk8").write_bytes(key.private_bytes(
            serialization.Encoding.DER, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()
        ))


if __name__ == "__main__":
    main()
