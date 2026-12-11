# Kubernetes audit logs

Kubernetes audit logs show the operations done in the Kubernetes API.

```bash
scripts/gcp-logs.py audit "$NAMESPACE" --start "2026-12-11 14:25" --end "2026-12-11 14:35"
```

The script removes read calls (`get`, `list`, `watch`), which hide the changes. To see the reads,
edit the `methodName` filter in the `audit` mode of the script. To follow one resource, add a
filter on `protoPayload.resourceName`, for example `statefulsets/camunda`.

The fields `status.code` and `status.message` are empty when the call succeeded. A denied or failed call has a code, for example 403, and must not be reported as the cause of a change.

## Finding the real actor behind a Teleport-proxied call

The output has the fields `principalEmail` and `authoritySelector`.

Users (real users and GitHub Actions) always connect to Kubernetes through the Teleport Kubernetes
Agent. When `principalEmail` is that agent (usually
`system:serviceaccount:teleport:teleport-agent`), the real user is in `authoritySelector`. Report
only the real user: the agent is how the infrastructure works, and naming it does not help the user.
