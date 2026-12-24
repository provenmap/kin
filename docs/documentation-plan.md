# Documentation plan

What is left to finish the documentation site and publish it. Checked against the code on 2026-12-24.

## Where it stands

- The site is in `website/`: 37 pages under Get started, Concepts, Guides, Operate and Reference, plus Contributing. It has search, light and dark modes, and Java API pages.
- The site builds with no broken links. The Java on the pages is compiled by Gradle, apart from six one-line fragments, and most of it runs as tests.
- All of it is in `main` since 2026-12-24.
- Nothing is on GitHub. The repository has no remote, and `.github/workflows/docs.yml` has never run.

## Decisions needed

| Question | Blocks | Recommendation |
| --- | --- | --- |
| Are the commerce kit and site edge node specs in `docs/` private? | Publishing the repository | If they are, publish from a new repository without the old history. They are in commits `ee9e6d2` and `e54f443`, so deleting the files is not enough. Other files in `docs/` also mention the commerce kit; read those too |
| Where should security reports go? | `SECURITY.md` | GitHub's private vulnerability reporting, so no address has to be published |

## 1. Commit the site and bring it up to date

- [x] Commit the work on `docs-site`.
- [x] Merge `main` into `docs-site`. What `main` added to the README is now in `docs/example-walkthrough.md` and `docs/built-against-the-spec.md`.
- [x] Run `./gradlew test apiDocs`, then `npm run build` in `website`. 171 tests passed on 2026-12-24.
- [x] Merge `docs-site` into `main`.

**Done when** `main` has the site, all tests pass (171 expected: 159 and the site's 12) and the site builds.

## 2. Document the workflow editor

- [x] Fix two mistakes in the task form first (branch `fix-task-form`, merged into `docs-site`). Ticking People, Agents and Robots meant people only, and the field for passing a task on asked for a role instead of an ability.
- [x] Add `operate/edit-workflows.mdx` with a screenshot, and link to it from the sidebar and the pages on the console, workflows and the graph spec.
- [x] In `contributing.md`, add the console's `npm test`.
- [x] Let an older version be published unchanged, so there is a way back. The page describes it.

Followed in the example on 2026-12-24: with the limit raised from 50 to 150, a refund of 85 went through without a review. The page uses 150 because the example's button picks a random amount between 65 and 115.

## 3. Finish the pages

- [x] Add a one-sentence `description` to each page.
- [x] Add a preview image for shared links. Its source is `website/social-card.html`.
- [x] Fix the console's "null inbox" text for a task that has a person but no role.
- [ ] Decide whether a person may decide a task offered to them. Today an approver whose role covers one inbox cannot, when the task names no role; only an approver for everything can.
- [ ] Ask someone who has not used the library to follow Get started from an empty project, and fix where they get stuck.

## 4. Rename the package

Done on 2026-12-24. The Maven group and the Java packages are `com.provenmap.durableagents`, under a domain ProvenMap owns. The artifact names are still `durable-agents-*`.

- [x] Change the group, the module names, the packages and their folders, and the paths in configuration files and pages.
- [x] Run all tests, `apiDocs` and the site build: 171 tests passed.
- [ ] Delete any data saved by earlier builds. Saved events carry the Java class name, so the renamed library cannot read them. The example's database is temporary and needs nothing.

## 5. Go public

Each step here is visible to others or hard to undo, so each needs a yes first. The question about the specs comes before any of them.

- [ ] Add `CONTRIBUTING.md` (a short pointer to the site's page) and `SECURITY.md`. The repository has neither.
- [ ] Add a workflow that runs the whole test suite and the console's `npm test`. The docs workflow only runs the site's own code.
- [ ] Create the GitHub repository and push. Check that the docs workflow builds; the deploy step is skipped until the next item.
- [ ] Set Pages to deploy from GitHub Actions, set the repository variable `PUBLISH_DOCS` to `true`, and run the workflow.
- [ ] Map the library with ProvenMap, publish its architecture board, and link to the board from the README and the site. Say there that ProvenMap makes the library.
- [ ] On the live site, check the links, search, images, the Java API pages and "Edit this page". The site may be served under a path such as `/pekko-agents/`, which local builds do not test.

**Done when** the site loads at its public address and a change merged to `main` appears there.

## 6. With the first release

- [ ] Prove to Maven Central that we own `provenmap.com`, then publish `0.1.0`.
- [ ] Rewrite `get-started/add-to-your-project.md`, which now says to build from source, and the version note in the README.
- [ ] Keep a copy of the pages for the release with `npx docusaurus docs:version 0.1.0`, and change the label "0.1 (unreleased)" in `docusaurus.config.js`.
- [ ] Start `CHANGELOG.md`.

## Order

Parts 1, 2 and 4 are done. Part 3 needs a decision about tasks and a trial by a new reader. Part 5 waits for the answer about the specs.
