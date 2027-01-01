"""Reconstruct the exact route ownership used by stages 99 and 111 from stage 131."""

MOVED_TO_RUNTIME = {
    "GET /admin/dispatches",
    "GET /admin/dispatches/page",
    "GET /admin/dispatches/{id}/decisions",
    "POST /admin/dispatches/{id}/compensate",
    "POST /admin/dispatches/{id}/verify",
}
POOL_ROUTES = {"GET /admin/models/capacity/pool", "PUT /admin/models/capacity/pool"}


def owners_before_domain_split(current):
    if len(current) != 220:
        raise ValueError("Reconcile the new HTTP inventory before verifying historical evidence")
    expected = dict(current)
    for key in POOL_ROUTES:
        if expected.pop(key, None) != "model":
            raise ValueError(f"Unexpected pool route owner for {key}")
    for key in MOVED_TO_RUNTIME:
        if expected.get(key) != "runtime":
            raise ValueError(f"Unexpected dispatch route owner for {key}")
        expected[key] = "tool"
    return expected
