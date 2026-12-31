# TODO

Issues and items to revisit, discovered during AI-assisted development and validation.

<!-- Usage: Ask Claude to "add a TODO" or edit this file directly. -->
<!-- Format: - [ ] Description (optional: context, file, severity) -->

## Open

- [ ] **Take the highest REST API version the server offers, without a hardcoded list** (`SlurmApiVersion`, `SlurmClient.detectApiVersion`)
  - Today a new Slurm release needs a plugin release: v0.0.46 was served by Slurm 26.11 but ignored until the enum got a constant and a spec
  - `GET /openapi/v3` lists every served version (`/slurm/vX/` path keys) in one request, 1.5 to 1.9 MB. Use it for detection and keep ping-through-the-list as the fallback
  - Safety: the generated types come from v0.0.42, so an unverified version can drop or retype a field and parse to `null`. Idea: run the checks of `SlurmApiCompatibilityTest` at runtime against the server's own spec, and take the highest offered version that passes. Also let the cloud pin accept any `v0.0.N`
- [ ] **Multi cloud instance testing** (ref: K8s plugin comparison)
  - [x] **[HIGH]** Add multi-cloud test class — `SlurmQueueTaskDispatcherTest`, `SlurmFolderPropertyTest`, `SlurmProvisioningLimitsTest`
  - [x] **[HIGH]** Test folder property inheritance with multiple clouds — `SlurmFolderPropertyTest`
  - [x] **[HIGH]** Test provisioning limits across multiple clouds — `SlurmProvisioningLimitsTest`
  - [x] **[HIGH]** Test pipeline jobs with cloud restrictions — `SlurmQueueTaskDispatcherTest.checkPipelinesRestrictedTwoClouds`
  - [x] **[HIGH]** JCasC round-trip test — `SlurmCasCTest`
  - [x] **[HIGH]** Launcher/agent lifecycle tests — `SlurmLauncherTest`, `SlurmAgentTest`
  - [ ] **[LOW]** Overlapping labels across clouds — neither K8s nor Slurm load-balances; no action unless we want to exceed K8s behavior
  - [ ] **[LOW]** Add help text to cloud field documenting "first available" fallback — K8s has this, we don't
- [ ] **Error messages not visible in build console for static-template provisioning** (`SlurmLauncher`)
  - When provisioned via a Jenkins label (no `slurmJobTemplate()` pipeline step), `jobTemplate.getListenerOrNull()` is null so `agent.runListener` is never set, and executor scanning finds nothing (agent never reached RUNNING). `getRunListener()` returns `TaskListener.NULL` → error messages fall back to the computer/agent log (Manage Jenkins → Nodes → agent → Log), not the build console.
  - Declarative agent path works correctly because `SlurmJobTemplateStepExecution` injects the build's `TaskListener` into the template before provisioning.
  - **Partial fix:** `JobUtils.findRunListenerForLabel()` + queue scan wired in `SlurmCloud.createPlannedNode()` (same PR as job status visibility). Error messages during provisioning should now reach the build console for `node('label')`; verify edge cases remain.
- [ ] **Graceful cloud deletion handling** (gap vs K8s plugin)
  - [ ] **[HIGH]** Add try/catch in SlurmAgent termination when cloud is missing — K8s logs warning + continues, we crash with IllegalStateException
  - [x] **[MED]** Periodic cleanup for orphaned Slurm jobs — `SlurmGarbageCollection` (opt-in per cloud; cancels stale `{cloudName}-*` jobs not tracked by live agents)
  - [x] **[MED]** **SlurmReaper** — inverse of GC (K8s plugin `Reaper`): remove Jenkins agent nodes when their Slurm job is no longer running; complements `SlurmGarbageCollection` (GC cancels orphan jobs, Reaper removes stale nodes)
- [ ] **Federated `getJobStatus()` reports coarse state (validated on a federated cluster, PR #28 follow-up)** (`SlurmClient.getJobStatus` / `resolveJobState`)
  - Verified end-to-end on a real federated cluster: job ID `67561473` (> `MAX_JOB_ID` `0x03FFFFFF`). Old singular `GET /job/{id}` returns `2017 Invalid JobID` (repro); new plural path works, build succeeds, and cancel works — Slurm shows `JobState=CANCELLED`, `squeue` empty, **no leak**. Core fix confirmed.
  - **[MED]** Nuance: the plural `GET /jobs/state/?job_id=<fedId>` returns a record whose `job_state` is empty/absent for a **terminal federated job** (while still in `slurmctld` memory), so `resolveJobState()` falls through to its `PENDING` default. Result: a just-cancelled federated job briefly reports `PENDING` instead of `CANCELLED`/`COMPLETED`, then returns `null` once it ages out. State granularity is effectively exists→`PENDING` vs gone→`null` for federated jobs. Does not affect provisioning (gated by JNLP connect) or cancellation (targets the ID directly), but status display is inaccurate.
  - Possible follow-up: for terminal detection, cross-check via a fuller endpoint (e.g. `GET /jobs/?job_id=` or accounting) or don't default empty `job_state` to `PENDING` once the job was previously seen RUNNING/connected.
- [ ] **Multi-agent-per-node host collisions (native launch)** — see [`docs/NATIVE_LAUNCH_MIGRATION_PLAN.md`](docs/NATIVE_LAUNCH_MIGRATION_PLAN.md) (validated on an 8-GPU node during the native-launch stopgap)
  - Native launch packs N agents on one node; anything bound/locked/written at host-global scope collides (old model was 1 machine = 1 build).
  - **[HIGH]** CK sccache/stunnel fixed localhost ports (`4226` / `127.0.0.1:6379`) collide under CK's `--network=host` → 2nd concurrent CK build dies `Server startup failed: Address in use`. Stopgap: run with `USE_SCCACHE=false`. Proper: unique `SCCACHE_SERVER_PORT` + stunnel `accept` per agent, or drop `--network=host`. MIOpen unaffected (ccache has no daemon). Plugin could expose a per-agent index/unique-port env for workloads to consume.
  - **[MED]** Git ref-repo mirror race (CK + MIOpen): shared `/var/jenkins/ref-repo` guarded by a **per-`NODE_NAME`** lock; N node names on one shared FS don't serialize → concurrent `git remote update` can corrupt. Fix: host-wide lock label or per-agent ref-repo path.
  - **[MED]** Memory not scheduler-enforced when the cluster select plugin is CPU-only (`CR_CPU`): `--mem` is a no-op (`AllocMem=0`), no per-agent RAM cap; runaway build can OOM-kill the agent JVM ("Connection was broken"). CPU (1/N) and GPU (gres:1) isolation do work. Needs cluster `CR_CPU_Memory` + cgroup `ConstrainRAMSpace`.
- [ ] **Slurm compute node visibility** (discovered during CK workload validation — agent page shows Jenkins synthetic name, not where the job landed)
  - [ ] **[LOW]** Optional env injection — expose `SLURM_JOB_ID` / `SLURM_NODELIST` on the Jenkins agent node for pipeline `echo $SLURM_NODELIST` / debugging
  - **Workaround today:** open the agent **Log** (launch log lists Slurm job ID when RUNNING); on the login node run `squeue -u $USER` or `scontrol show job <id>`; inside the running pipeline use `sh 'hostname'` (build is already on the compute node, but Jenkins UI does not show that hostname)

## Done

- [x] **Slurm restarted agent jobs after a node failure (issue #82)** (`fix/issue-82-node-failure-requeue`)
  - Every job is submitted with `requeue: false`. Generated scripts exit before the agent starts when `SLURM_RESTART_COUNT` is above 0; custom scripts are unchanged
  - `SlurmReaper` names the job, state and node in the build log when it removes an agent whose job ended. An agent that had connected and whose job is PENDING again is removed and its job cancelled once idle past the grace
  - A `PENDING` reading does not end a running build, because a federated job can read as PENDING while it runs
  - Not added: a template option for `requeue`, and a `slurmAgent()` retry condition. `retry(conditions: [agent()])` covers a lost agent

- [x] **Simultaneous first launches raced on the agent.jar download (issue #78)** (`fix/issue-78-agent-jar-race`)
  - Native launch with `downloadJar` shared `{workdir}/agent.jar`, so a job could run a jar another job was still writing
  - Each agent now downloads its own copy to `{workdir}/agents/{agent}/agent.jar` at every launch; the exit trap removes it. Same idea as the K8s plugin's per-pod `emptyDir` for `agentInjection`
  - The download is tried up to three times. A live burst of eight agents lost one to a connection reset before this was added
  - Not changed: VMoCS keeps its check for an existing jar, because the path is inside the job's own guest

- [x] **Builds aborted when Slurm could not allocate a node (issue #74)** (`fix/issue-74-keep-builds-queued`)
  - Only an invalid job from a template written in the pipeline (`slurmJobTemplate` / declarative `agent slurm`) cancels the build it claimed. Slurm errors for an invalid request (partition, account, QOS and similar) count even when they come back as HTTP 500 (part of #63)
  - No node or capacity (error 2014 and similar), HTTP 405, a job that fails or passes its deadline before RUNNING, NODE_FAIL / BOOT_FAIL, and any rejected static template leave the build queued and say why in the console
  - Submit failures are classified by Slurm `error_number` first, then HTTP status (`SlurmSubmitFailure`)
  - Per-template backoff (`SlurmProvisioningBackoff`): 30s, doubling to 5 min, one probe agent per window. Cleared when Slurm accepts a job
  - `inheritFrom` copies the saved template instead of changing it, and the copy has its own ID

- [x] **Optional provisioning metrics** (`feature/optional-provisioning-metrics`)
  - Counters and a submit-to-connect timer in the Metrics plugin registry when that plugin is installed
  - No dependency on the Prometheus plugin; it scrapes the same registry if present
  - Absent Metrics plugin: provisioning is unchanged

- [x] **Provisioner subtracted connecting agents twice (issue #71)** (`fix/issue-71-double-subtraction`)
  - Core's `NodeProvisioner` already removes planned and connecting agents from `excessWorkload`; `SlurmCloud.doProvision` removed the launching agents (and idle executors) again, so only about half of the queued builds got a Slurm job
  - Demand is now `min(excessWorkload, buildable queue items for the label that no launching agent has claimed)`. The claims are the ones `createPlannedNode` already records, so an agent counts only against the item it was planned for. This also covers the overlapping-label count in #66 (the in-provisioning set is no longer subtracted)
  - Test: `SlurmProvisionerDemandTest` (drives the real `NodeProvisioner` with agents that stay connecting; 8 waiting items end with 8 agents, was 1)
  - Not changed: #65 (agents stuck LAUNCHING after the job is RUNNING) and #66's per-label claim for unlabeled items, which are claimed when the agent launches

- [x] **Reaper cancelled RUNNING jobs on temporarily offline agents (issue #68)** (`fix/issue-68-reaper-temporarily-offline`)
  - `SlurmReaper` and `SlurmGarbageCollection` decide on the remoting channel, not `isOnline()`. A connected agent that the disk space monitor (or an admin) marked temporarily offline keeps its Slurm job; the build finishes and run-once retention ends the agent
  - A RUNNING job is not cancelled while a build still holds an executor. The offline grace starts once the agent is idle
  - A reaper cancel logs the offline cause to the controller log, the agent log, and the build console when a build listener is known
  - Live check: `scripts/jenkins-instance/run-disk-space-offline-scenario.ps1`

- [x] **One plugin release talks to several Slurm REST API versions** (`feature/multi-slurm-api-versions`)
  - `SlurmApiVersion` lists v0.0.42 to v0.0.46. The client is generated once from the v0.0.42 spec and the version in each request path is replaced at runtime
  - A cloud auto-detects the newest version the server answers on (first call, cached with the client for 30 minutes), or is pinned with **REST API version** / JCasC `apiVersion`. Test Connection shows the version
  - The build no longer runs Python: `src/main/openapi/client/slurm-client.json` is committed, and specs moved out of `src/main/resources` so they are not shipped. `jackson-databind-nullable` is no longer bundled
  - Unknown enum values from a newer server parse to a sentinel instead of failing the response
  - `SlurmApiCompatibilityTest` checks the six operations and the fields the plugin uses against the spec of each version (v0.0.43 to v0.0.45 specs from SlinkyProject/slurm-client, v0.0.46 generated on a Slurm 26.11.0 controller). v0.0.45 drops the display-only ping fields `pinged` and `mode`; v0.0.46 widens several `int32` fields to `int64`, which the test accepts
  - Not yet run against a live cluster on any version

- [x] **Template UI minimum time limit (issue #60)** (`fix/issue-60-minimum-time-limit`)
  - Template form has Minimum Time Limit (minutes) beside Time Limit. Empty or 0 is not sent. The value must be ≤ the time limit
  - Help text notes that Slurm may start the job in a shorter slot and kill it (exit 143, "Connection was broken")
  - Jenkinsfile `agent { slurm { timeMinimum '60' } }` and JSON `time_minimum` (integer or `{set, number}`) both map onto the same field
  - Review: `{set:false}` stays unset even when `number` is present. `0` is an explicit clear, so it overrides an inherited minimum and is still omitted from the submitted job

- [x] **Surplus pending Slurm jobs after the queue drains (issue #58)** (`fix/issue-58-unclaimed-slurm-jobs`)
  - [PR #57](https://github.com/naveenrajm7/slurm-plugin/pull/57) is the collapsed-label fix. On mici-alola that collapse is what made `inProvisioning` drop to 0 after the agent connected, so the next pass submitted another job
  - This change is the step after that: an agent that cannot claim a queued build cancels its Slurm job instead of waiting out the connect timeout. Those unclaimed jobs were still pending after the queue was empty
  - A not-yet-connected agent with a multi-word template label counts in `getInProvisioning` for `gfx1101`, so one queued executor does not plan a second node

- [x] **Offline agents stay registered and hold the template cap (issue #54)** (`fix/reap-stuck-slurm-agents`)
  - A failed launch sets persisted `launchFailed`, so `isLaunchSupported()` is false and `OnceRetentionStrategy` cannot relaunch the corpse
  - The "Not retrying" path removes the node. A save that puts the agent back after `terminate()` is removed again
  - `SlurmReaper` deletes offline agents with no job, a missing or finished job, or a still-running job whose channel has been gone past a short grace, and cancels that job
  - `liveJobIdsForCloud()` is online agents and agents still inside the connect wait, so an offline computer no longer shields its Slurm job from garbage collection

- [x] **Space-separated template labels stay separate atoms (issue #56)** (`fix/split-agent-label-atoms`)
  - `SlurmComputer.setAcceptingTasks` no longer calls `Jenkins.getLabel` on the whole label string. That call cached the string as one `LabelAtom`, and `Label.parse` then assigned that single atom to every later agent
  - Template matching splits tokens itself, so a previously cached joined atom does not hide `gfx1101` / `miopen` from `canTake` or the queue listener lookup

- [x] **Cloud statistics treat a spare agent as a launch failure (issue #50)** (`fix/cloudstats-handoff-not-launch-failure`)
  - A queue item another executor took while the build is still running is an informational handoff (`Queue item taken by another executor; cancelling Slurm job <id>`), not `Build finished` and not a `FAIL` launch row
  - Abort, a finished build, and a cancelled queue item keep the failure message and the failure statistic
  - Pending rows say `no node yet` instead of `on None assigned`, and a long wait is a threshold plus `was PENDING for …` once the job leaves `PENDING`
  - After connect, operation names the build; completion records `Agent removed` and the build result (`SUCCESS` is OK, anything else is WARN)

- [x] **Abort before connect leaves the agent and Slurm job (issue #45)** (`fix/abort-cancels-pending-slurm-job`)
  - Provisioning claims the queued build for that agent. `waitForAgentConnection` watches it.
  - If that build is aborted or finishes before JNLP connect, the launcher cancels the Slurm job and deletes the node.
  - A later build gets a new agent and a new Slurm job. Post-connect Run Once behavior is unchanged.

- [x] **WebSocket vs inbound JNLP is configurable (issue #46)** (`fix/agent-connection-mode`)
  - Cloud and template Agent connection radios sit outside the launch-mode radios
  - Template inherits the cloud unless it selects WebSocket or inbound JNLP itself
  - Generated Native, Pyxis, and VMoCS commands append `-webSocket` only for WebSocket. Custom scripts are unchanged

- [x] **Unique agent names when one provision call plans several agents (issue #40)** (`fix/unique-provisioned-agent-names`)
  - `generateAgentName()` appends an atomic sequence and skips names already planned or already registered
  - `addNode` is refused when that name already exists, so a second planned node cannot replace the agent `launch()` is updating
  - Regression: workload 2 yields two registered nodes, each with the job id its own launch stored; cloud-stats has one activity per name that both receives the launch attachment and enters operating; garbage collection does not cancel those jobs while the nodes are online

- [x] **Federated Slurm: job status & cancel fail (issue #28)** (`cursor/fix-federated-job-status-cancel`)
  - Singular `/job/{id}` GET/DELETE reject federated job IDs (`>= MAX_JOB_ID`) before reaching `slurmctld` → status polling and cancellation fail, jobs leak after builds
  - `SlurmClient.cancelJob()` now uses plural `DELETE /slurm/v0.0.42/jobs/` (`slurmDeleteJobs`) with `jobs=[id]` + explicit `SIGKILL`; inspects per-job signal errors
  - `SlurmClient.getJobStatus()` now uses `GET /slurm/v0.0.42/jobs/state/` (`slurmGetJobsState`) with server-side `job_id` filtering (no `MAX_JOB_ID` guard, federation-safe)

- [x] **Slurm compute node visibility** (`feature/slurm-compute-node-visibility`)
  - Resolve allocated nodes from `job_resources.nodes` when top-level `nodes` is absent (live slurmrestd on 24.11)
  - Build console: `[Slurm] Slurm job <id> on node(s) <host>` when agent connects; status polls include nodes when known
  - Agent page: `SlurmJobStatusAction` sidepanel shows job ID, partition, compute node(s); REST poll updates fields
  - Agent description updated with partition + compute node(s) once placement is known
  - E2e: `scripts/e2e/run-compute-node-visibility-test.ps1`

- [x] **Slurm job status visibility while provisioning** (`feature/slurm-job-status-visibility`)
  - Build console logs `[Slurm] Slurm job <id>: <state> (<reason>)` on each state change during `waitForAgentConnection()`
  - `JobUtils.findRunListenerForLabel()` wires build `TaskListener` for static-template `node('label')` provisioning
  - Agent page: `SlurmJobStatusAction` box + REST poll of `slurmJobInfo`
  - Fail-fast on `CANCELLED` / missing job (404)
  - Note: offline cause during launch uses live status in agent UI only (`setTemporaryOfflineCause` blocks scheduling)
