# Documentation plan

What is left to finish the documentation site and publish it. Checked against the code on 2026-12-24.

## Where it stands

- The site is in `website/`: 36 pages under Get started, Concepts, Guides, Operate and Reference, plus Contributing. It has search, light and dark modes, and Java API pages.
- The site builds with no broken links. The Java on the pages is compiled by Gradle, apart from six one-line fragments, and most of it runs as tests.
- All of it is uncommitted on the branch `docs-site`, which is one commit behind `main`. The missing commit is `92800d0`, the workflow editor in the console.
- Nothing is on GitHub. The repository has no remote, and `.github/workflows/docs.yml` has never run.

## Decisions needed

| Question | Blocks | Recommendation |
| --- | --- | --- |
| Are the commerce kit and site edge node specs in `docs/` private? | Publishing the repository | If they are, publish from a new repository without the old history. They are in commits `ee9e6d2` and `e54f443`, so deleting the files is not enough. Other files in `docs/` also mention the commerce kit; read those too |
| Which name replaces `io.durableagents`? We do not own `durableagents.io` (answered 2026-12-24) | Maven Central, and going public | Use a name we can prove is ours: a domain we own, or `io.github.<account>`. Buying `durableagents.io` would avoid the rename, if it is for sale. Decide before the repository is public, because a later change breaks every user's build |
| Where should security reports go? | `SECURITY.md` | GitHub's private vulnerability reporting, so no address has to be published |

## 1. Commit the site and bring it up to date

- [ ] Commit the work on `docs-site`.
- [ ] Merge `main` into `docs-site`. Expect one conflict, in `README.md`. Keep the short README, and move what `main` added to it:
  - the "To change a workflow" paragraph goes to `docs/example-walkthrough.md`, which also still has the old sentence about editing a new version
  - the counts go to `docs/built-against-the-spec.md`: 159 tests instead of 158, and 5 for ConsoleTest instead of 4
- [ ] Run `./gradlew test apiDocs`, then `npm run build` in `website`.
- [ ] Merge `docs-site` into `main`.

**Done when** `main` has the site, all tests pass (171 expected: 159 and the site's 12) and the site builds.

## 2. Document the workflow editor

The only mention today is one table row in `operate/console.mdx`.

Fix these two mistakes in the task form first (`console/frontend/src/StepForm.tsx`), or the page would describe wrong behaviour:

- [ ] **Who can take a task.** Ticking People, Agents and Robots removes `assignTo.kinds` from the spec, but the engine reads a missing `kinds` as people only. Write all three, and show a missing `kinds` as People.
- [ ] **When time runs out.** The form asks for a role. For a `task` step the engine reads `escalateTo` as an ability; only a `human` step uses a role. Change the label and the suggestions for `task`.

Then:

- [ ] Add `operate/edit-workflows.mdx`: who may publish, changing a step, adding and removing steps, how problems are shown, publishing with a reason, and Edit as JSON. State the limits: steps cannot be dragged, a draft is lost when the browser reloads, and running instances keep their version.
- [ ] Add a screenshot of a step being edited.
- [ ] Add the page to `sidebars.js`, and link to it from `operate/console.mdx`, `concepts/workflows.md` and `reference/graph-spec.md`.
- [ ] In `contributing.md`, add `npm test` in `console/frontend`, which tests the editing rules.

**Done when** someone can follow the page in the example, change the refund limit from 50 to 80, and see a request for 65 refunded without a review.

## 3. Finish the pages

- [ ] Add a one-sentence `description` to each page. None of the 36 has one; search engines and link previews use it.
- [ ] Add a preview image for shared links (`themeConfig.image`). None is set.
- [ ] Fix the console's "null inbox" text for a task that has a person but no role (`pages/Approvals.tsx`, `pages/Home.tsx` and `pages/Workflows.tsx`).
- [ ] Ask someone who has not used the library to follow Get started from an empty project, and fix where they get stuck.

## 4. Rename the package

Skip this part if we buy `durableagents.io`. Maven Central checks only the group name, but the Java packages use the same name, so change both together. Do it after part 1, so the site and `main` are renamed once.

- [ ] Change the group and module names in `build.gradle.kts`, and the package in all 243 tracked Java files and the site's untracked ones, with their folders.
- [ ] Change the places the compiler does not check: `reference.conf`, the `.proto` file, the logging XML files, the output folder in the console's `vite.config.ts`, and the Markdown pages.
- [ ] Rebuild the console, then run all tests, `apiDocs` and the site build.
- [ ] Delete data saved by earlier builds. Saved events carry the Java class name, so the renamed library cannot read them.

**Done when** searching the repository for `io.durableagents` and `io/durableagents` finds nothing, and all tests pass.

## 5. Go public

Each step here is visible to others or hard to undo, so each needs a yes first. The first two decisions above, and the rename in part 4, come before any of them.

- [ ] Add `CONTRIBUTING.md` (a short pointer to the site's page) and `SECURITY.md`. The repository has neither.
- [ ] Add a workflow that runs the whole test suite and the console's `npm test`. The docs workflow only runs the site's own code.
- [ ] Create the GitHub repository and push. Check that the docs workflow builds; the deploy step is skipped until the next item.
- [ ] Set Pages to deploy from GitHub Actions, set the repository variable `PUBLISH_DOCS` to `true`, and run the workflow.
- [ ] On the live site, check the links, search, images, the Java API pages and "Edit this page". The site may be served under a path such as `/pekko-agents/`, which local builds do not test.

**Done when** the site loads at its public address and a change merged to `main` appears there.

## 6. With the first release

- [ ] Prove to Maven Central that the group name is ours, then publish `0.1.0`.
- [ ] Rewrite `get-started/add-to-your-project.md`, which now says to build from source, and the version note in the README.
- [ ] Keep a copy of the pages for the release with `npx docusaurus docs:version 0.1.0`, and change the label "0.1 (unreleased)" in `docusaurus.config.js`.
- [ ] Start `CHANGELOG.md`.

## Order

Do 1 first: the site exists only as uncommitted files on one computer. Parts 2 and 3 need no decisions and can go in either order. Part 4 waits for the new name. Part 5 waits for part 4 and for the answer about the specs.
