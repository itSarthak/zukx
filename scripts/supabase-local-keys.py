#!/usr/bin/env python3
"""Print the local Supabase API keys (HS256 JWTs) for the secret in compose.yaml.

Local development only. The secret below is the same fixed value compose.yaml gives Realtime,
so nobody should ever reuse it outside this machine.
    python3 scripts/supabase-local-keys.py
"""

import base64
import hashlib
import hmac
import json

SECRET = "zukx-local-supabase-jwt-secret-not-for-production"
# Far future on purpose: these are long-lived local keys, like Supabase's own local defaults.
EXPIRES = 4102444800  # 2100-01-01


def b64(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def token(role: str) -> str:
    head = b64(json.dumps({"alg": "HS256", "typ": "JWT"}, separators=(",", ":")).encode())
    body = b64(json.dumps({"iss": "zukx-local", "role": role, "exp": EXPIRES}, separators=(",", ":")).encode())
    sig = hmac.new(SECRET.encode(), f"{head}.{body}".encode(), hashlib.sha256).digest()
    return f"{head}.{body}.{b64(sig)}"


if __name__ == "__main__":
    print(f"JWT_SECRET={SECRET}")
    print(f"ANON_KEY={token('anon')}")
    print(f"SERVICE_ROLE_KEY={token('service_role')}")
