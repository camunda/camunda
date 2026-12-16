"""The web apps of a load test namespace and how to reach them."""

from dataclasses import dataclass

KEYCLOAK_SERVICE = "keycloak"
# Keycloak's public issuer URL is fixed to http://localhost:18080 (see camunda-platform-values-defaults.yaml),
# so the local port must equal the service port for the OIDC redirects to work.
KEYCLOAK_PORT = 18080

FIRST_USER = "demo"
FIRST_USER_SECRET_KEY = "identity-firstuser-password"


@dataclass(frozen=True)
class App:
    service: str
    remote_port: int
    # Fixed because the OIDC redirect URIs of the app point at it, for example Optimize's
    # http://localhost:8083/api/authentication/callback.
    local_port: int
    path: str


APPS = {
    "optimize": App("optimize", 80, 8083, "/"),
    "identity": App("identity", 80, 8084, "/"),
    "operate": App("camunda-gateway", 8080, 8080, "/operate"),
    "tasklist": App("camunda-gateway", 8080, 8080, "/tasklist"),
}
