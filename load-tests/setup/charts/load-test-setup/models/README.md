# Custom process models and payloads

Use this folder to run a custom process with the generic load test images. You do not need to
build a custom image.

Put process models (`.bpmn`, `.dmn`, `.form`) and payloads (`.json`) in this folder. The chart
puts them into the `load-test-models` ConfigMap and mounts it at `/models` in the starter and the
workers. A ConfigMap holds at most 1 MiB.

Then use the files by path, for example:

```shell
make install \
  additional_load_test_configuration="--set load-tester.starter.bpmnXmlPath=/models/my-process.bpmn \
  --set load-tester.starter.processId=my-process \
  --set load-tester.starter.payloadPath=/models/start-payload.json \
  --set load-tester.workers.worker.jobType=my-job-type \
  --set load-tester.workers.worker.payloadPath=/models/worker-payload.json"
```

The starter and the workers read the files only at startup. After you change a file, restart them:

```shell
kubectl rollout restart deployment starter worker
```

The models use index 0 of `global.extraVolumes` and `global.extraVolumeMounts`. Use index 1 or
higher for other volumes.

The chart ignores this README.
