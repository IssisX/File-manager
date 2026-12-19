# RecoveryActivity extraction

The numbered rows drive move.py. Names are in the original package. All overloads move together.
The activity retains the declarations and initialization order of all fields, nested types, companion,
callbacks, permission and saved-state handling, test hooks and tiny lateinit checks. Existing renderers
stay separate. No changes to task policy, transfers, file operations or layout.

| Step | Destination (.kt) | Functions |
| --- | --- | --- |
| 1 | CopiesUi | copiesPage scanCopies |
| 2 | FilesUi | lastKnownTotals loadDirectory loadFolderTotals knownFolderBytes folderEntries setFolderSort showFilesOverflow bindFilesSortValue applyFilesSort browse |
| 2 | FileRowsUi | activeFileView publishFileEntries toggleFileView viewModeButton tableRows twoColumnList selectZone createFolderRowHolder bindFolderRowHolder createFileRowHolder bindFileRowHolder createGridTileHolder bindGridTileHolder |
| 2 | SortUi | filesSortField filesSortPointsUp filesSortChipText flipFolderSort folderSortForField filesViewChip listSortChipText listSortField sortFieldPanel pickListSort sortButtonText sortControl |
| 2 | LargestUi | setLargestSort requestMoreLargestFiles newLargestRowsTop scrollListAfterLayout largestPage |
| 2 | SearchUi | scopeLabel chooseScope pickScope setScope orderedHits selectSort searchPage |
| 2 | SearchWork | cancelSearch find mergeContentMatches startCatalogSearch |
| 2 | SelectionUi | hasSelection clearSelection selectionPage updateSelectionBar visibleEntries visibleHits selectListed remapSelectedInsideFolder selectionActions |
| 2 | FileDetailsUi | showFileDetailsDialog |
| 3 | HomeUi | home storageSpace bindHomeSpace setTextIfChanged homeLargestValue homeFolderDescription bindHomeFolderRows refreshHome syncHome showValue searchToolValue recoveryRow |
| 3 | GroupsUi | groupsPage groupCard groupsTypicalCost groupsLiveCard updateGroupsLive groupsFailed group describedFiles quickExcerpt approve |
| 3 | GoalPlanActivityUi | reloadGoalPlans goalsPage buildLocalGoalPlan refineGoalPlanWithClaude |
| 3 | GoalPlanWork | showClaudeBatchPicker claudeLimitLabel runClaudeBatches confirmAndApplyGoalPlan executeGoalPlan |
| 3 | CleanupUi | reviewKey analyzeCleanup cleanupPage analyzeGroup |
| 3 | SettingsActivityUi | preferences |
| 3 | ClaudeActivityUi | claudeState claudeSpentSoFar refreshClaude stopClaude showClaudeSheet explainClaudeSetup |
| 4 | DriveActivityUi | drivePage openDrivePage refreshLiveDriveBanner |
| 4 | DriveAuthorization | driveAuthRequest describeAuthFailure handleDriveError refreshDriveTokenSync driveAuthorize acceptDrive |
| 4 | DriveUploadWork | preflightForDrive startOffloadSelection startOffload openDriveDestinationBrowser uploadDriveTargets resumePendingEntries |
| 4 | DriveRemovalWork | confirmDriveRemoval removeVerifiedReceipts |
| 4 | DriveReceiptWork | loadLocalReceipts onDriveServiceState isDirectDriveReceipt connectDriveAccount openRemoteReceiptCopy |
| 4 | LocalFileOperations | promptCreateFolder promptRenameFile promptRenameFolder mutationReady mutateSelection mutate |
| 4 | FileMutationReviewUi | confirmSelectionMutation showSelectionMutationReview confirmMutation showMutationReview |
| 4 | FileSharing | open share |
| 5 | CatalogWork | storageRoot invalidateBrowse refreshCatalogView catalogComplete scan |
| 5 | IndexActivityUi | refreshIndexOverview indexBatch indexPage |
| 5 | IndexWork | isIndexingActive setAutomaticIndexPaused requestAutomaticIndex pauseDeviceIndexing cancelAutomaticIndex scheduleAutomaticIndex |
| 5 | PhoneStatusWork | phoneStatusText writePhoneStatus |
| 5 | ScreenPictureWork | scheduleScreenPicture captureScreenPicture copyWindowInto saveScreenPicture appBuild |
| 5 | ScreenSetWork | startScreenSet pauseScreenSet resumeScreenSet cancelScreenSet screenSetIdle runScreenSetStep captureSetStep drawSetPage drawSetDialog restoreScreen encodeSetParts finishScreenSet |
| 6 | ActivityStatusUi | setStatus showResult refreshWork activityJobs activeTaskJob showActivitySheet activityJobRow |
| 6 | ActivityUiHelpers | dp bytes row card section counted |
| 6 | ActivityWork | laneState laneBusy anyLaneBusy laneExecutor prioritizedActiveLane cancelLane stopAll stopWork pauseFinding resumeFinding ui update runLaneTask runLaneTaskWithNext |
| 6 | ActivityShellUi | applyResponsiveMetrics switch openSearchField render |
| 0 | RecoveryActivity | onCreate onNewIntent onConfigurationChanged restoreState captureListScroll selectionFile saveSelection loadSelection onStart onPause onStop granted allowed onSaveInstanceState dispatchTouchEvent onResume onActivityResult requestNotificationPermissionIfNeeded onBackPressed onDestroy |
| 0 | RecoveryActivity | submitIndexWorkerBarrierForTest submitAnalysisWorkerBarrierForTest isFindingPausedForTest isAnalyzingForTest submitPhoneStatusBarrierForTest startScreenSetForTest screenSetStepsDoneForTest isBusyForTest isIndexingActiveForTest isAutomaticIndexPausedForTest isLaneBusyForTest currentPageForTest openPageForTest holdMutationLaneForTest isMutationBusyForTest duplicateOffloadTargets |

## Running a step

From a clean branch at current main, with Python 3, JDK 17 and GRADLE_HOME pointing at Gradle 8.11.1,
run `python3 tools/recovery/move.py 1` (replace 1 with the step). The Java helper reads Kotlin PSI
using Gradle's own libraries. No app dependencies or build changes. Pass `--hold name name` for
functions touched by active branches. Rerun the relevant step after they land. A changed inventory
requires updating the map first. Preserve both delete paths and check all external operations.

Inspect the emitted visibility list against actual callers and exposed types. Keep class checks behind
members, import nested types, companion names and inherited Android constants, and relabel explicit
activity receivers. Preserve reflective JVM names while in the class. Use direct test calls only upon
extraction. Save the report in the PR, tick CHECKLIST.md and compare with current main before squash.
If main touched a moved function, regenerate from the new source. Never hand-merge a body.
