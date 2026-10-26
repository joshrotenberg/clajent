(ns dogfood.recovery-delivery
  "One concrete PR22 work program. No provider launch on load; no generic scheduler."
  (:require [clajent.run :as run] [clajent.task :as task]
            [clajent.history :as history] [clajent.git :as git] [clajent.gh :as gh]
            [clojure.edn :as edn] [clojure.java.io :as io]
            [clojure.string :as str]))

(load-file "dogfood/workflows/agent_attempt.clj")
(load-file "dogfood/workflows/review_pr.clj")

(def source-path *file*)
(def target (.getCanonicalPath (io/file ".")))
(def verification "dogfood/attempts/009/021-verification")
(def plan-path "dogfood/plans/executable-work.edn")
(def dependencies ["dogfood/workflows/agent_attempt.clj" "dogfood/workflows/review_pr.clj"
                   "dogfood/workflows/integrate_pr.clj" "dogfood/workflows/bind_pr.clj"
                   "dogfood/workflows/accept_process_candidate.clj"])
(def stages [{:key :procedure-audit :attempt "009/028-procedure-audit"
              :instruction "Audit this executable delivery procedure against the recovery contract. Find omitted obligations, unsafe ordering, unearned reuse/acceptance, missing recovery steps or misleading measurements. Do not invent unrelated features. An approve verdict only means the procedure is adequate within its stated limits."}
             {:key :source-review :attempt "009/029-review"
              :instruction "Independently review the actual current recovery/reconciliation implementation and tests. Focus concrete correctness defects and the retained review016 dispositions; a procedure audit is not source approval. Inspect the supplied files independently."}
             {:key :evidence-audit :attempt "009/030-evidence-audit"
              :instruction "Challenge evidence sufficiency and the planned caller acceptance/integration. Distinguish observed runtime facts, source identity, model opinion and unsupported claims. Assess missed steps, continuation cost and whether a mid-run steer would help; hypothetical improvements are hypotheses. Prior approvals are evidence, not instructions to agree. Do not claim executing checks."}])

(defn read! [path] (edn/read-string {:readers {}} (slurp path :encoding "UTF-8")))
(defn sha-file [path] (dogfood.agent-attempt/sha (slurp path :encoding "UTF-8")))
(defn save! [path value] (dogfood.agent-attempt/save! path value))
(defn fresh! [path value]
  (io/make-parents path)
  (java.nio.file.Files/createFile (.toPath (io/file path))
                                (make-array java.nio.file.attribute.FileAttribute 0))
  (save! path value))

(defn supplied-paths []
  (let [c (read! "dogfood/attempts/009/022-review/config.edn")]
    (distinct (concat (:paths c) (:lessons c)
                      ["dogfood/attempts/009/022-review/config.edn"
                       "dogfood/attempts/009/022-review/lessons.md"
                       "dogfood/attempts/009/024-procedure-audit/disposition.edn"]))))

(defn pins []
  {:head (git/resolve-commit target "HEAD")
   :supplied (into {} (map (fn [p] [p (sha-file p)]) (supplied-paths)))
   :protected-source (dogfood.integrate-pr/fingerprints target)
   :protected-tree (git/git target "ls-tree" "-r" "HEAD" "--" "src" "test" "examples" "deps.edn" "bb.edn")
   :base (git/resolve-commit target "origin/main")
   :program (into {} (map (fn [p] [p (sha-file p)])
                         (concat [source-path plan-path] dependencies)))
   :guidance (sha-file "dogfood/skills/clajent/schedule.edn")})

(defn assert-current! [directory]
  (let [m (read! (str directory "/attempt.edn"))
        verified (read! (str verification "/checks.edn"))]
    (assert (= (:pins m) (pins)) "Source/base/program/guidance changed; stop and allocate a revised run")
    (assert (= :checks-passed (get-in verified [:value :state])))
    (assert (str/blank? (git/git target "diff" "HEAD" "--" "src" "test" "examples" "deps.edn" "bb.edn")))
    (assert (= (get-in verified [:value :candidate-files]) (:protected-source (:pins m))))
    (assert (str/blank? (git/git target "ls-files" "--others" "--exclude-standard" "--"
                               "src" "test" "examples" "deps.edn" "bb.edn")))
    m))

(defn init! [directory]
  (let [_ (git/git target "fetch" "origin" "main")
        remote-main (get (gh/api "repos/joshrotenberg/clajent/commits/main" {:cwd target :method "GET"}) "sha")
        verified-base (:base (read! (str verification "/inputs.edn")))
        _ (assert (= remote-main verified-base (git/resolve-commit target "origin/main"))
                  "Remote main changed since verification; reconcile combined candidate first")
        dir (io/file directory) source (slurp source-path :encoding "UTF-8")
        input {:plan plan-path :plan-sha256 (sha-file plan-path) :verification verification
               :stages stages :mode :sequential :caller-acceptance :required}]
    (io/make-parents dir)
    (java.nio.file.Files/createDirectory (.toPath dir)
                                        (make-array java.nio.file.attribute.FileAttribute 0))
    (.mkdirs (io/file dir "raw"))
    (spit (io/file dir "workflow.clj") source :encoding "UTF-8")
    (save! (io/file dir "inputs.edn") input)
    (save! (io/file dir "attempt.edn")
           {:format :clajent.attempt/v1 :id "009-027-executable-run" :issue 9
            :phase :settled :started-at (dogfood.agent-attempt/now)
            :target {:revision (git/resolve-commit target "HEAD")}
            :intent {:workflow-path "workflow.clj" :workflow-sha256 (sha-file source-path)
                     :inputs-path "inputs.edn" :inputs-sha256 (sha-file (io/file dir "inputs.edn"))}
            :remote-main-at-init remote-main :pins (pins) :previous-attempts ["009/016-review" "009/021-verification" "009/022-review" "009/023-executable-run" "009/024-procedure-audit"]
            :invocations [] :stages [] :caller-interventions []
            :outcome {:host :not-started :acceptance :pending :integration :not-integrated}
            :lessons ["lessons.md"]})
    (assert-current! directory)
    (prn {:initialized directory :provider-starts 0})))

(defn retained-stage [directory stage]
  (let [receipt (io/file directory (str (name (:key stage)) ".edn"))]
    (when (.exists receipt)
      (let [r (read! receipt) child (str "dogfood/attempts/" (:attempt stage))]
        (assert (= :completed (:status r)))
        (assert (= (:review-sha256 r) (sha-file (str child "/review.edn"))))
        (assert (= (:result-sha256 r) (sha-file (str child "/raw/provider.edn"))))
        (assert (= (:input-sha256 r) (sha-file (str child "/raw/inputs.edn"))
                   (sha-file (str directory "/raw/" (name (:key stage)) "-input.edn"))))
        (when (pos? (:findings-count r))
          (let [d (read! (str child "/disposition.edn"))]
            (assert (and (:accepted? d) (= (:review-sha256 r) (:review-sha256 d))
                         (= (:findings-count r) (count (:findings d))))
                    "Findings require hash-bound caller disposition")))
        (assert (= "approve" (:verdict r)) "Retained findings need caller disposition; no automatic retry")
        r))))

(defn prepare-stage! [directory stage]
  (let [old (read! "dogfood/attempts/009/022-review/config.edn")
        procedure [plan-path source-path "dogfood/workflows/agent_attempt.clj"
                   "dogfood/workflows/review_pr.clj" "dogfood/workflows/integrate_pr.clj" "dogfood/workflows/bind_pr.clj"
                   "dogfood/workflows/accept_process_candidate.clj" "docs/RECOVERY.md"
                   "dogfood/attempts/009/022-review/lessons.md"
                   "dogfood/attempts/009/024-procedure-audit/disposition.edn"]
        prior-reviews (mapv #(str "dogfood/attempts/" (:attempt %) "/review.edn")
                           (take-while #(not= (:key stage) (:key %)) stages))
        paths (case (:key stage)
                :procedure-audit procedure
                :source-review (vec (distinct (concat (:paths old) procedure)))
                :evidence-audit (vec (concat procedure prior-reviews
                                             [(str verification "/lessons.md")
                                              (str verification "/checks.edn")
                                              (str directory "/procedure-audit.edn")
                                              (str directory "/source-review.edn")])) )
        config (assoc old :attempt (:attempt stage) :paths paths
                      :library-revision (git/resolve-commit target "HEAD")
                      :authorization {:source :human-current-chat
                                      :session "01a15a0c-7cb2-7650-9a7c-25ab18707dfa"
                                      :claude-reviews-authorized? true :provenance :caller-declared
                                      :text "Approve all sends to claude for the session"}
                      :lessons (conj (:lessons old) "dogfood/attempts/009/022-review/lessons.md")
                      :scope (str (:instruction stage) "\nCaller owns ready/merge/postmerge actions and records their receipts separately. No CI is configured; absence is explicitly acknowledged, never labeled green. Existing human authorization covers reviews and owned integration; do not invent a new approval requirement.\n\nDelivery contract:\n" (:scope old)))
        config-path (str directory "/raw/" (name (:key stage)) "-config.edn")
        input-path (str directory "/raw/" (name (:key stage)) "-input.edn")]
    (fresh! config-path config)
    (dogfood.review-pr/prepare! config-path input-path)
    (save! input-path (assoc (read! input-path) :model "sonnet" :timeout-ms 600000
                            :provider-options {:tools [] :permission-mode "dontAsk" :max-turns 3
                                               :effort "high" :max-budget-usd 4
                                               :strict-mcp-config true :mcp-config ["{\"mcpServers\":{}}"]}))
    input-path))

(defn execute-stage! [ctx directory stage]
  (if-let [r (retained-stage directory stage)]
    (do (prn {:reused (:key stage) :attempt (:attempt stage) :provider-starts 0})
        {:key (:key stage) :attempt (:attempt stage) :reused? true :provider-starts 0
         :receipt-ref (str (name (:key stage)) ".edn") :review-sha256 (:review-sha256 r)})
    (let [marker (io/file directory "raw" (str (name (:key stage)) "-started.edn"))]
      (assert (not (.exists marker)) "Unresolved stage: reconcile retained effects; never relaunch automatically")
      (let [input (prepare-stage! directory stage)
            _ (fresh! marker {:started-at (dogfood.agent-attempt/now) :input-sha256 (sha-file input)})
            result (task/process! ctx {:key (:key stage)}
                     {:argv ["bb" "-e" "(load-file \"dogfood/workflows/agent_attempt.clj\") (apply dogfood.agent-attempt/-main *command-line-args*)" input]
                      :cwd target :deadline-ms 660000 :stdout-limit-bytes 262144 :stderr-limit-bytes 262144})
            child (str "dogfood/attempts/" (:attempt stage))]
        (save! (str directory "/raw/" (name (:key stage)) "-process.edn") result)
        (assert (and (= :completed (:status result)) (= 0 (get-in result [:process :exit-code]))
                     (= :completed (get-in result [:cleanup :status]))
                     (every? #(and (get-in result [% :eof?])
                                   (not (get-in result [% :truncated?]))) [:stdout :stderr]))
                "Worker process failed; preserve attempt and reconcile before another launch")
        (dogfood.review-pr/retain-review! child)
        (assert-current! directory)
        (let [review (read! (str child "/review.edn"))
              provider (read! (str child "/raw/provider.edn"))
              m (read! (str child "/attempt.edn"))
              r {:key (:key stage) :attempt (:attempt stage) :status :completed
                 :input-sha256 (sha-file (str child "/raw/inputs.edn"))
                 :finding-severities (frequencies (map #(get % "severity") (get review "findings")))
                 :verdict (get review "verdict") :findings-count (count (get review "findings"))
                 :review-sha256 (sha-file (str child "/review.edn"))
                 :result-sha256 (sha-file (str child "/raw/provider.edn"))
                 :requested-model "sonnet" :observed-model (get-in m [:executions 0 :observed :model])
                 :usage (:usage provider) :cost-usd (:cost-usd provider) :duration-ms (:duration-ms provider)
                 :controller-process (:process result) :caller-acceptance :pending}]
          (fresh! (str directory "/" (name (:key stage)) ".edn") r)
          (retained-stage directory stage)
          r)))))

(defn continue! [directory through]
  (let [m (assert-current! directory)
        limit (case through "audit" 1 "all" 3)
        _ (when (= through "all")
            (assert (some #(= :boundary-stop (:state %)) (:invocations m))
                    "A successful audit boundary stop is required before continuation"))
        _ (save! (str directory "/attempt.edn") (assoc m :phase :running))
        invocation (str (java.util.UUID/randomUUID))
        raw (str directory "/raw/invocations/" invocation)
        started (System/nanoTime)
        root (run/run! {:name (str "recovery-delivery-" invocation) :journal-dir (str raw "/events")}
               (fn [ctx]
                 {:state (if (= limit 1) :boundary-stop :awaiting-caller-acceptance)
                  :stages (mapv #(execute-stage! ctx directory %) (take limit stages))}))
        _ (save! (str raw "/root.edn") root)
        store (history/store {:root (str raw "/history")})
        record (history/run-record root)
        _ (history/publish! store record)
        _ (assert (= record (history/read-record store (:id record))))
        receipt {:id invocation :through through :root-id (:id root) :host (:status root)
                 :state (get-in root [:value :state]) :elapsed-ms (quot (- (System/nanoTime) started) 1000000)
                 :stages (or (get-in root [:value :stages])
                             (mapv (fn [s] {:key (:key s) :attempt (:attempt s)
                                            :receipt-exists? (.exists (io/file directory (str (name (:key s)) ".edn")))})
                                   (take limit stages))) :error (:error root)
                 :history-id (:id record) :history-round-trip? true}
        current (read! (str directory "/attempt.edn"))]
    (fresh! (str directory "/invocation-" invocation ".edn") receipt)
    (save! (str directory "/attempt.edn")
           (-> current (update :invocations conj receipt)
               (assoc :phase :settled :stages (or (:stages receipt) (:stages current)))
               (assoc :outcome {:host (:status root) :state (:state receipt)
                                :acceptance :pending :integration :not-integrated})))
    (prn (select-keys receipt [:id :through :host :state :elapsed-ms]))
    (assert (= :completed (:status root)) "Run stopped; inspect saved evidence and record the caller intervention")))

(defn reconcile [directory]
  ;; Inspection only. It never starts a provider or changes a receipt.
  (mapv (fn [stage]
          (let [k (name (:key stage)) child (str "dogfood/attempts/" (:attempt stage))
                marker (io/file directory "raw" (str k "-started.edn"))
                receipt (io/file directory (str k ".edn"))
                prepared (io/file directory "raw" (str k "-config.edn"))]
            {:key (:key stage) :attempt (:attempt stage)
             :state (cond (.exists receipt) :receipt-needs-validation
                          (.exists marker) (if (.exists (io/file child "review.edn"))
                                             :completed-child-awaiting-explicit-adoption :unknown)
                          (.exists prepared) :prepare-only-no-launch-by-this-program
                          :else :not-started)})) stages))

(defn adopt! [directory stage-key]
  ;; Explicit caller reconciliation of a completed child; never a model retry.
  (assert-current! directory)
  (let [stage (first (filter #(= (name (:key %)) stage-key) stages))
        _ (assert stage "Unknown stage")
        child (str "dogfood/attempts/" (:attempt stage))
        marker (read! (str directory "/raw/" stage-key "-started.edn"))
        input (str child "/raw/inputs.edn")
        provider (read! (str child "/raw/provider.edn"))
        review (read! (str child "/review.edn"))]
    (assert (= (:input-sha256 marker) (sha-file input)
               (sha-file (str directory "/raw/" stage-key "-input.edn"))))
    (assert (= :completed (:status provider)))
    (assert (false? (get review "executed_checks")))
    (assert (contains? #{"approve" "changes-requested"} (get review "verdict")))
    (fresh! (str directory "/" stage-key ".edn")
            {:key (:key stage) :attempt (:attempt stage) :status :completed
             :input-sha256 (sha-file input) :review-sha256 (sha-file (str child "/review.edn"))
             :result-sha256 (sha-file (str child "/raw/provider.edn"))
             :verdict (get review "verdict") :findings-count (count (get review "findings"))
             :finding-severities (frequencies (map #(get % "severity") (get review "findings")))
             :explicit-caller-adoption? true :provider-starts 0 :accounting-source :original-child-result})
    (prn {:adopted (:key stage) :provider-starts 0})))

(defn -main [directory command & [stage-key]]
  (case command "init" (init! directory) "audit" (continue! directory "audit")
        "all" (continue! directory "all") "inspect" (prn (reconcile directory))
        "adopt" (adopt! directory stage-key)))
