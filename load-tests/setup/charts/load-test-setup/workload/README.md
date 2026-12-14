# Custom workload: process models and payloads

Use this folder to run a custom process with the generic load test images. You do not need to
build a custom image.

This needs a starter image that deploys models from a file path: `main`, or 8.8 and later after
the backport. 8.7 does not support it.

Put process models (`.bpmn`, `.dmn`, `.form`) and payloads (`.json`) into
`charts/load-test-setup/workload` of your load test folder, which `newLoadTest.sh` creates. Do not
add them to this folder in the repository. The chart puts them into the `load-test-workload`
ConfigMap and mounts it at `/workload` in the starter and the workers.

- A ConfigMap holds at most 1 MiB.
- File names can contain only letters, digits, `-`, `_` and `.`.

Then use the files by path, for example:

```shell
make install \
  additional_load_test_configuration="--set load-tester.starter.bpmnXmlPath=/workload/my-process.bpmn \
  --set load-tester.starter.processId=my-process \
  --set load-tester.starter.payloadPath=/workload/start-payload.json \
  --set load-tester.workers.worker.jobType=my-job-type \
  --set load-tester.workers.worker.payloadPath=/workload/worker-payload.json"
```

The starter and the workers read the files only at startup. After you change a file, run
`make install-load-test-setup` again to update the ConfigMap. Then restart the starter and each
worker deployment, for example:

```shell
kubectl -n <namespace> rollout restart deployment starter worker
```

Every load test mounts `/workload`, also without files. The mount uses index 0 of
`global.extraVolumes` and `global.extraVolumeMounts`. Use index 1 or higher for other volumes.
