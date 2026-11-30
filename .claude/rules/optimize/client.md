---
paths:
- "optimize/client/src/**"
- "optimize/client/package.json"
- "optimize/client/vite.config.ts"
---

# Optimize frontend

Read `optimize/client/FRONTEND_OVERVIEW.md` before structural changes. E2E tests have their own
instructions in `optimize/client/e2e/AGENTS.md`.

- Use Yarn, not npm. Run `yarn install` in `optimize/client`. Its `postinstall` runs `wireModules`,
  which makes `src/modules/*` and `src/components/*` importable by bare name
  (`import {Button} from 'components'`).
- `yarn start` runs the Vite dev server and `yarn build` runs `tsc` and then `vite build`, so a type
  error fails the build. Unit tests run with `yarn test`, which is react-scripts/Jest, not Vitest.
- `src/components/` holds routes and pages. `src/modules/` holds shared components, hooks, services
  and utilities.
- UI text goes through the translation module. The keys live in
  `optimize/backend/src/main/resources/localization/en.json` and `de.json`. Add every new key to
  both files.
- Migrations in progress: write new code in TypeScript, as functional components with hooks (no
  class components, no new HOCs), using Carbon (`@carbon/react`). Migrate the code you touch when
  that's cheap.

