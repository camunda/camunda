---
paths:
- "optimize/backend/src/main/java/**"
---

# Optimize backend layering

Read the "Code Structure" section of `optimize/backend/README.md` before adding endpoints or
services.

- `*RestService` classes (under `rest/`) define the endpoints and validate input. They call
  `*Service` classes and never touch the database.
- `*Service` classes (under `service/`) hold the business logic. One endpoint may use several
  services.
- Only `*Reader` / `*Writer` implementations (under `service/db/`) talk to Elasticsearch or
  OpenSearch. Services depend on the interface, never on an `*ES`/`*OS` class.
- Request payloads are `*RequestDto` and responses are `*ResponseDto`/`*Response`. Follow the
  naming already used in the package you are in.
- `...Id` and `...Key` fields follow C7 naming (see `optimize/AGENTS.md`). Don't rename them.

