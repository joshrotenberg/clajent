(require '[clojure.java.io :as io] '[clajent.git :as git] '[clajent.skills :as skills])
(load-file "dogfood/workflows/integrate_pr.clj")
(let [facts (fn [purpose args returns invariants] {:purpose purpose :arguments args :returns returns :invariants invariants})
      d {:format :clajent.skill/v1 :id :clajent.schedule/passive-recovery :version 1 :namespace 'clajent.schedule
         :summary "Own one process-local scheduler; checkpoint observations, restore paused, reconcile explicit evidence and admit future work deliberately."
         :when ["A caller owns task handlers and needs interval/one-shot scheduling or passive restart diagnosis."]
         :related '[clajent.run clajent.task clajent.history clajent.proc]
         :pitfalls ["Stop the prior controller and establish single ownership before resuming; there is no lease or exactly-once claim."
                    "A checkpoint is not atomic with external effects; missing terminal evidence is unknown."
                    "Host terminal status is not caller acceptance or proof of complete journal persistence."
                    "save! never replaces a target; supply a new explicit normalized absolute path with an existing parent."
                    "Supply plain data without source metadata; use (list ...) rather than a location-annotated quoted list when necessary."
                    "Use native process receipts for child PID/exit evidence; do not assume ProcessHandle/current exists in Babashka."]
         :examples [{:path "examples/clajent/recovery_example.clj" :var 'clajent.recovery-example/demo}
                    {:path "dogfood/workflows/schedule_restart_fixture.clj" :var 'dogfood.schedule-restart-fixture/-main :requires-local-retained-evidence true :runnable-standalone? false}]
         :provenance {:status :observed :library-revision (git/resolve-commit (.getCanonicalPath (io/file ".")) "HEAD")
                      :source-sha256 (into {} (map (fn [p] [p (dogfood.integrate-pr/sha (slurp p))]) ["src/clajent/schedule.clj" "src/clajent/internal/schedule_store.clj"]))
                      :sources ["docs/RECOVERY.md" "dogfood/attempts/009/005-focused/lessons.md" "dogfood/attempts/009/008-history-restart-bb/lessons.md" "dogfood/attempts/009/009-history-restart-jvm/lessons.md"]
                      :observed-usage-attempts ["009/006-restart-bb" "009/007-restart-jvm" "009/008-history-restart-bb" "009/009-history-restart-jvm"] :verified-attempts []}
         :operations
         {'clajent.schedule/create (facts "Create a passive owner with explicit fresh task handlers and optional clock/journal-dir." ["options"] "Local scheduler handle." ["No handler/timer starts here; keep the handle out of persisted data."])
          'clajent.schedule/add! (facts "Register one exact schedule identity, input and cadence." ["scheduler" "id/task/input/at-ms, optional every-ms/enabled?"] "Plain registered facts." ["Handlers are functions of context and input; IDs are keywords or strings."])
          'clajent.schedule/checkpoint (facts "Collect terminal facts and capture versioned definitions/cursors." ["scheduler"] "Plain clajent.schedule/v1 checkpoint." ["No functions/handles/clocks/timer configuration is serialized; no atomic-effects guarantee."])
          'clajent.schedule/save! (facts "Publish an immutable bounded checkpoint." ["checkpoint" "normalized absolute path" "optional max-bytes"] "Supplied checkpoint." ["Parent exists; duplicate target fails; links are rejected. Keep the current owner separately."])
          'clajent.schedule/read-file (facts "Read exactly one bounded strict UTF8/EDN checkpoint." ["normalized absolute path" "optional max-bytes"] "Validated plain checkpoint." ["No restoration, work, discovery or replay."])
          'clajent.schedule/reconcile (facts "Classify never-started, terminal or unknown observations." ["checkpoint" "optional {:results {schedule-id terminal-workflow-record}}"] "Pure reconciliation report." ["Every supplied result matches the latest run UUID/name/input; no history scan." "Retain journal-error as incomplete persistence; unknown is not success."])
          'clajent.schedule/restore (facts "Create a new owner from a checkpoint and explicit handlers/evidence." ["checkpoint" "handlers, optional clock/journal-dir/results"] "New scheduler with snapshot reconciliation/recovery facts." ["All schedules paused/inactive, no handles or timer; tick cannot admit them before explicit resume."])
          'clajent.schedule/resume! (facts "Explicitly admit future occurrences." ["scheduler" "schedule ID" "for restored schedules: missed policy, optional acknowledge-unknown?"] "Updated plain schedule facts." ["Restored records require :missed :skip or :coalesce; unknown also needs :acknowledge-unknown? true." "Acknowledgement is not evidence of old success or a replay request; exhausted one-shots need a new identity."])
          'clajent.schedule/tick! (facts "Collect terminal facts and admit at most one due run per schedule." ["scheduler"] "Admission/skip receipts." ["Per-schedule overlap is skipped, missed idle intervals coalesce; only enabled schedules can run."])
          'clajent.schedule/snapshot (facts "Collect terminal observations and inspect plain scheduler state." ["scheduler"] "Facts including reconciliation, per-schedule recovery and timer state." ["Snapshots are evidence; private metadata is not an extension API."])
          'clajent.schedule/run-handle (facts "Get this owner's most recent live run handle." ["scheduler" "ID"] "Run handle or nil." ["Restoration never recreates the old process's handle."])
          'clajent.schedule/close! (facts "Close admission and optionally request cancellation of owned runs." ["scheduler" "optional {:cancel? true}"] "First-close boolean." ["Cooperative cancellation does not kill arbitrary host work or resume old runs."])}}
      p "dogfood/skills/clajent/schedule.edn"]
  (assert (not (.exists (io/file p))))
  (assert (:valid? (skills/validate d)))
  (dogfood.integrate-pr/save! p d)
  (let [loaded (skills/read-file (.getCanonicalPath (io/file p)))
        selected (skills/select [(:definition loaded)] {:namespaces '[clajent.schedule]})
        rendered (skills/render selected {:max-chars 12000})]
    (assert (:complete? rendered)) (prn (select-keys rendered [:chars :sha256 :complete?]))))
