# Evidence for camunda/camunda#72519: the reported breaking changes are false positives

The OC REST breaking-change check reported 25 `response-required-property-removed` findings for
`POST /user-tasks/search`. They come from oasdiff running in default mode: the items schema moved
from the flat `UserTaskResult` to `UserTaskSearchResult`, an `allOf` of `UserTaskResult` plus
`variables`, and oasdiff does not merge the `required` list of an `allOf` branch.

`check-wire-compat.mjs` resolves the `allOf` and checks the wire contract itself: no required
response property of the 8.10.0 baseline is missing, the response the gateway returns (the strict
fixture of `UserTaskQueryControllerTest`, with valid cursors) is valid against the baseline schema,
and old requests are still accepted. Negative controls show the validation does see required
properties.

```shell
cd webapp/client && npm ci   # once: provides ajv and json-schema-ref-parser
cd ../.. && node .github/scripts/oas-breaking-change-check/evidence-72519/check-wire-compat.mjs [baselineRef] [headRef]
```

It does not run oasdiff itself and does not cover SDK-level type names (the split does rename the
items type in generated clients; see the PR discussion).
