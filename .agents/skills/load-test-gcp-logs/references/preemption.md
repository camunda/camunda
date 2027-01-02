# Kubernetes node preemption events

GCP can preempt a Kubernetes node at any time and stop the pods that run on it.
`kubectl get pod -o wide` shows the node the pod runs on now, which is not the node it ran on when
it failed. Search by time window instead:

```bash
scripts/gcp-logs.py preempt "$NAMESPACE" --start "2026-12-11 14:25" --end "2026-12-11 14:35"
```

To check a pod failure:

1. Get the node of the pod at the time of the failure from the `Scheduled` event of the pod:
   `scripts/gcp-logs.py events "$NAMESPACE" --pod <pod> --start <time> --end <time>`.
2. Check whether that node name appears in the preemption result, shortly before the pod failure.
