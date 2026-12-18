# SIM Hub branch and merge rules

- `main` and `develop` are separate, long-lived branches. Keep both; never automatically delete either or merge one into the other. Promote only the explicitly selected features through a separate short-lived branch and PR.
- Within the user's authorized task, automatically merge other short-lived development, fix, or release branches into their specified target (`develop` or `main`) when the scope and target are clear and the relevant tests and every required repository check pass on the current PR head. Do not ask again solely to merge when those conditions are met.
- Confirm the PR is mergeable and required review discussions are resolved. A failed, missing, pending, or stale test or required check blocks merging. Never bypass branch protection or merge an unverified new head; fix or report failures.
- If merging triggers a release or deployment, the user must have authorized that effect as part of the task. Do not treat merge authorization as permission to deploy production services.
