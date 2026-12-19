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
- Database access goes through `*Reader` / `*Writer` interfaces (under `service/db/`) by
  convention. The import pipelines follow it strictly. Some areas have their own database-facing
  classes instead: the `*Repository` classes in `service/db/repository/`, report evaluation
  (`service/db/{es,os}/report/`), the Zeebe record fetchers
  (`service/importing/zeebe/fetcher/{es,os}/`) and `StatusCheckingService{ES,OS}`. Use what the
  area you are in already uses, and don't add database client calls to a `*RestService` or a plain
  `*Service`.
- Services depend on the database-agnostic interface, never on an `*ES`/`*OS` class.
- Request payloads are `*RequestDto` and responses are `*ResponseDto`/`*Response`. Follow the
  naming already used in the package you are in.
- `...Id` and `...Key` fields follow C7 naming (see `optimize/AGENTS.md`). Don't rename them.

