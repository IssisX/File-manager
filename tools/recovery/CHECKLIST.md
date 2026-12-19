# RecoveryActivity progress

A tick records code included in this revision. See the corresponding PR for check results and exceptions.
Resume using [the move map and instructions](PLAN.md). Read open PRs and fetch recent branches before
every step. Skip their active edits with `--hold`, then revisit the deferred names before the final step.

- [x] 1. Copies screen and scan. Run the screen robot.
- [x] 2. Files, row holders, sorting, Largest, search, selection and file details.
- [x] 3. Storage, groups, goals, cleanup, settings and Claude.
- [x] 4. Drive, local file operations, review and sharing.
- [x] 5. Catalog, indexing, status reporting and screen capture.
- [x] 6. Shared activity status, helpers, lanes and page switching. Run the final screen robot.

## Active overlap

The scan PR (#47) merged before step 2. Its new catalogComplete helper joins CatalogWork in step 5.
No deferred moves.

## Noticed

On unchanged main (37badb6), stoppedFolderDeletionPreservesAccumulatedChangesAndScans failed locally at GoalDrivenManagementTest.kt line 1494. It assumes a particular first child from listFiles(). The Android APK check passed. Left both the operation and test alone.

## Final scope

All six groups extracted. No held functions. 204 functions now live in 34 extension files.
The activity retains 35 original functions, its companion helper, seven initialization guards,
all fields, nested types, permission checks, saved state, callbacks and test hooks.
