# RecoveryActivity progress

A tick records code included in this revision. See the corresponding PR for check results and exceptions.
Resume using [the move map and instructions](PLAN.md). Read open PRs and fetch recent branches before
every step. Skip their active edits with `--hold`, then revisit the deferred names before the final step.

- [x] 1. Copies screen and scan. Run the screen robot.
- [ ] 2. Files, row holders, sorting, Largest, search, selection and file details.
- [ ] 3. Storage, groups, goals, cleanup, settings and Claude.
- [ ] 4. Drive, local file operations, review and sharing.
- [ ] 5. Catalog, indexing, status reporting and screen capture.
- [ ] 6. Shared activity status, helpers, lanes and page switching. Run the final screen robot.

## Active overlap

At step 1 the scan PR (#47) still owns scan, home, mutate, mutateSelection, removeVerifiedReceipts,
activityJobs, refreshWork, resumeFinding, scheduleAutomaticIndex, startCatalogSearch, phoneStatusText,
onResume and onDestroy. Recheck before moving any of these. Lifecycle overrides stay in the class.

## Noticed

No unrelated defects recorded.
