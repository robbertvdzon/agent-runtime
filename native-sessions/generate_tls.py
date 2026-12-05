#!/usr/bin/env python3
"""Maak een private CA en gescheiden server-/clientcertificaten. CA-key blijft bij de beheerder."""
from __future__ import annotations

import argparse
from datetime import datetime, timedelta, timezone
import ipaddress
import json
import os
from pathlib import Path
import secrets
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.serialization import pkcs12
from cryptography.x509.oid import NameOID, ExtendedKeyUsageOID


def write(path, data):
    fd = os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    with os.fdopen(fd, "wb") as stream: stream.write(data)


def issue(ca_key, ca, name, server_ip=None, dns=None):
    key = ec.generate_private_key(ec.SECP256R1())
    now = datetime.now(timezone.utc)
    builder = x509.CertificateBuilder().subject_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, name)]))
    builder = builder.issuer_name(ca.subject).public_key(key.public_key()).serial_number(x509.random_serial_number())
    builder = builder.not_valid_before(now - timedelta(minutes=5)).not_valid_after(now + timedelta(days=365))
    builder = builder.add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
    builder = builder.add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), critical=False)
    builder = builder.add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(ca_key.public_key()), critical=False)
    builder = builder.add_extension(x509.KeyUsage(digital_signature=True, content_commitment=False, key_encipherment=False, data_encipherment=False,
        key_agreement=False, key_cert_sign=False, crl_sign=False, encipher_only=False, decipher_only=False), critical=True)
    builder = builder.add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH if server_ip else ExtendedKeyUsageOID.CLIENT_AUTH]), critical=True)
    if server_ip:
        names = [x509.IPAddress(ipaddress.ip_address(server_ip))]
        if dns: names.append(x509.DNSName(dns))
        builder = builder.add_extension(x509.SubjectAlternativeName(names), critical=False)
    return key, builder.sign(ca_key, hashes.SHA256())


def generate(output: Path, server_ip: str, server_name: str):
    ipaddress.ip_address(server_ip)
    output.mkdir(mode=0o700, parents=True, exist_ok=True)
    if output.is_symlink(): raise ValueError("Uitvoermap mag geen symlink zijn")
    os.chmod(output, 0o700)
    if any(output.iterdir()): raise ValueError("Gebruik een nieuwe private uitvoermap; bestaande sleutels worden niet vervangen")
    now = datetime.now(timezone.utc)
    ca_key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "Robberts native service CA")])
    ca = (x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(ca_key.public_key()).serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(minutes=5)).not_valid_after(now + timedelta(days=3650))
        .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
        .add_extension(x509.SubjectKeyIdentifier.from_public_key(ca_key.public_key()), critical=False)
        .add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(ca_key.public_key()), critical=False)
        .add_extension(x509.KeyUsage(digital_signature=True, content_commitment=False, key_encipherment=False, data_encipherment=False,
            key_agreement=False, key_cert_sign=True, crl_sign=True, encipher_only=False, decipher_only=False), critical=True)
        .sign(ca_key, hashes.SHA256()))
    server_key, server = issue(ca_key, ca, server_name, server_ip, server_name)
    client_key, client = issue(ca_key, ca, "robberts-assistent")
    pem = serialization.Encoding.PEM
    key_bytes = lambda key: key.private_bytes(pem, serialization.PrivateFormat.PKCS8, serialization.NoEncryption())
    for file, value in [("ca.key", key_bytes(ca_key)), ("ca.pem", ca.public_bytes(pem)), ("server.key", key_bytes(server_key)),
        ("server.pem", server.public_bytes(pem)), ("client.key", key_bytes(client_key)), ("client.pem", client.public_bytes(pem))]: write(output / file, value)
    password = secrets.token_urlsafe(36)
    write(output / "client-password", password.encode())
    write(output / "client.p12", pkcs12.serialize_key_and_certificates(b"robberts-assistent", client_key, client, [ca], serialization.BestAvailableEncryption(password.encode())))
    return {"directory": str(output), "serverExpiresAt": server.not_valid_after_utc.isoformat(), "clientExpiresAt": client.not_valid_after_utc.isoformat(),
        "caFingerprintSha256": ca.fingerprint(hashes.SHA256()).hex()}


def main():
    parser = argparse.ArgumentParser(); parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--server-ip", required=True); parser.add_argument("--server-name", required=True)
    args = parser.parse_args(); os.umask(0o077)
    print(json.dumps(generate(args.output, args.server_ip, args.server_name)))


if __name__ == "__main__": main()
