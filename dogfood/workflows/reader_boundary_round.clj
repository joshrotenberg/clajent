(ns dogfood.reader-boundary-round
  "Concrete round-two script phases. Caller owns edits, judgment and publication."
  (:require [clajent.git :as git] [clajent.proc :as proc] [clajent.skills :as skills]
            [clojure.edn :as edn] [clojure.java.io :as io] [clojure.string :as str]))
(load-file "dogfood/workflows/agent_attempt.clj")
(load-file "dogfood/workflows/review_pr.clj")
(def directory "dogfood/attempts/executable-work/002")
(def target (.getCanonicalPath (io/file ".")))
(def plan-path "dogfood/plans/reader-boundary.edn")
(defn read! [p] (edn/read-string (slurp p :encoding "UTF-8")))
(defn sha [p] (dogfood.agent-attempt/sha (slurp p :encoding "UTF-8")))
(defn save! [p x] (dogfood.agent-attempt/save! p x))
(defn facts [name] (read! (str directory "/" name "/raw/root.edn")))
(defn fingerprints [] (dogfood.integrate-pr/fingerprints target))
(defn event! [event]
  (let [path (str directory "/round.edn") prior (if (.exists (io/file path)) (read! path)
                  {:format :clajent.dogfood.round/v1 :round 2 :base (git/resolve-commit target "origin/main") :events []})]
    (save! path (update prior :events conj (assoc event :recorded-at (str (java.time.Instant/now)))))))
(def roles {:requirements "004-requirements" :proposal "005-proposal" :review "009-review"})
(def lessons ["dogfood/attempts/009/039-review/lessons.md"
              "dogfood/attempts/009/051-evidence-audit/lessons.md"
              "dogfood/attempts/executable-work/002/001-baseline/lessons.md"
              "dogfood/attempts/executable-work/002/002-schedule-proof/lessons.md"])
(defn pins [paths] (into {} (map (fn [p] [p (sha p)]) paths)))
(defn disposition! [name]
  (let [d (read! (str directory "/" name "/disposition.edn"))]
    (assert (:accepted? d) "Caller disposition is required")
    (assert (= (:review-sha256 d) (sha (str directory "/" name "/review.edn"))))
    (assert (= (:accepted-source d) (fingerprints)) "Source changed since caller disposition")))
(defn predecessor! [role]
  (case role
    :requirements
    (do (assert (= :completed (:status (facts "002-schedule-proof"))))
        (assert (= :failed (:status (facts "003-pinned-baseline"))))
        (doseq [runtime ["bb" "jvm"]]
          (assert (:passed? (read! (str directory "/003-pinned-baseline/" runtime "-probe-guide.edn"))))
          (let [rows (:rows (read! (str directory "/003-pinned-baseline/raw/" runtime "-facts.edn")))]
            (assert (= #{:cr-depth :cr-metadata :namespace-prefix-chain}
                       (set (map :case (filter #(pos? (:reader-admissions %)) rows))))))))
    :proposal (do (disposition! "004-requirements") (assert (= :completed (:status (facts "010-catalog-baseline")))))
    :review (let [r (facts "008-verification")]
              (assert (= :completed (:status r)))
              (assert (= :checks-passed (get-in r [:value :state])))
              (assert (= (fingerprints) (get-in r [:value :candidate-files]))))))
(defn numbered [role p]
  (let [lines (str/split-lines (slurp p))
        start (if (= p "docs/SKILLS.md")
                (or (first (keep-indexed #(when (str/starts-with? %2 "## Issue11 first runtime contract") %1) lines)) 0) 0)
        end (if (and (= role :requirements) (= p "test/clajent/skills_test.clj"))
              (or (first (keep-indexed #(when (str/starts-with? %2 "(deftest explicit-catalog") %1) lines)) (count lines)) (count lines))]
    (str "\nFILE " p " [supplied lines " (inc start) "-" end "; full-file SHA256 " (sha p) "]\n"
         (str/join "\n" (map-indexed #(str (+ start %1 1) ": " %2) (subvec (vec lines) start end))) "\n")))
(defn prepare! [role]
  (assert (contains? roles role))
  (predecessor! role)
  (let [child-name (roles role) child (str directory "/" child-name) input-path (str directory "/raw/" child-name "-input.edn")
        _ (assert (not (.exists (io/file child))) "Never replay a started/unknown child")
        _ (assert (not (.exists (io/file input-path))) "Prepared input already exists; reconcile it")
        paths (vec (concat ["src/clajent/skills.clj" "test/clajent/skills_test.clj" "docs/SKILLS.md" plan-path]
                           (when (= role :requirements) ["dogfood/workflows/reader_boundary_round.clj"])
                           (when (= role :proposal) [(str directory "/004-requirements/acceptance.edn")
                                                     (str directory "/010-catalog-baseline/summary.edn")])
                           (when (= role :review) [(str directory "/008-verification/summary.edn")
                                                   (str directory "/004-requirements/acceptance.edn")
                                                   (str directory "/005-proposal/disposition.edn")
                                                   (str directory "/007-focused/lessons.md")])
                           lessons))
        contract (if (= role :proposal)
                   "Return exactly JSON: {verdict: approve|changes-requested, findings: [], executed_checks:false, edits:[{file,before,after,purpose}], rationale}. Quote JSON keys. Propose minimal exact-before/exact-after edits only for src/clajent/skills.clj, test/clajent/skills_test.clj and docs/SKILLS.md. Test edits must be separately applicable before source edits to prove red. Do not edit workflow/receipts. approve means a proposed candidate, not completed product work."
                   "Return exactly JSON: {verdict: approve|changes-requested, findings:[{severity:high|medium|low,file,line,problem,recommendation}], executed_checks:false, rationale}. Quote JSON keys.")
        prompt (str "Clajent executable-work round2 role " (name role) ". Read-only supplied material; tools disabled. Never delegate, mutate, publish or claim executed checks. " contract
                    "\nKnown baseline: both runtimes admit CR-hidden depth/metadata and recursive namespace prefixes to edn/read; sentinel prevents actual overflow. LF/CRLF depth rejects, valid comments retain meaning. Audit/fix the conservative skills reader, preserving namespaced maps, strings/escapes, schema, file bounds, canonical hashes and public APIs. Prefer a small direct-header check over importing the schedule parser or building a framework. Specify negative parser-admission and positive boundary tests. Requirements role reviews acceptance/order before implementation; proposal role produces data; review role assesses the actual verified candidate. Caller owns application, disposition, verification and merge.\n"
                    "Initial001 fixture pin gap is retained;003 confirms with pre-load hash. Prior prototype/harness failures are adverse evidence. No causal superiority is assumed. Native host permissions/absolute cwd/assertions are explicit. Earlier selected skill versions stay preserved.\n"
                    (when (= role :review)
                      "Current candidate includes caller corrections preserving valid namespace-prefix whitespace/comments and top-level registration of all three new tests.006 is only partial red proof;011 is actual17tests277assertions27failures0errors both runtimes,007 passes17/277 and exact31catalog outcomes. Existing old nested-deftest declarations remain outside this repair and are a concrete round3 task; do not imply all declared legacy tests ran. Full008 is the actual committed candidate verification. No provider independently executed checks or applied edits.\n")
                    "HEAD " (git/resolve-commit target "HEAD") " BASE " (git/resolve-commit target "origin/main")
                    "\nBASELINE FACTS\n" (slurp (str directory "/003-pinned-baseline/raw/bb-facts.edn"))
                    (slurp (str directory "/003-pinned-baseline/raw/jvm-facts.edn"))
                    "\nCURRENT FILES/PLAN/SELECTED LESSONS (explicit slices labelled)\n" (apply str (map #(numbered role %) paths)))
        loaded (skills/read-file (.getCanonicalPath (io/file "dogfood/skills/clajent/skills.edn")))
        rendered (skills/render (skills/select [(:definition loaded)] {:namespaces ['clajent.skills]}) {:max-chars 12000})
        _ (assert (:complete? rendered))
        _ (assert (<= (+ (count prompt) (:chars rendered) 64) 70000) "Bundle exceeds declared cap; trim explicitly before launch")
        pinned (pins (vec (distinct (concat paths ["dogfood/workflows/reader_boundary_probe.clj"
                                                  "dogfood/workflows/reader_boundary_round.clj"
                                                  "dogfood/workflows/agent_attempt.clj" "dogfood/skills/clajent/skills.edn"]))))
        input {:issue 11 :id (str "round2-" child-name) :attempt-dir (str target "/" child) :target target :library-root target
               :provider :claude :model "sonnet" :timeout-ms 600000
               :provider-options {:tools [] :permission-mode "dontAsk" :max-turns 3 :effort "high" :max-budget-usd 4
                                  :strict-mcp-config true :mcp-config ["{\"mcpServers\":{}}"]}
               :goal (str "Round2 " (name role)) :scope :skills-reader-boundary :prompt prompt :allowed-writes []
               :previous-attempts (mapv #(str "executable-work/002/" %)
                                       (filter #(.exists (io/file directory %))
                                               ["001-baseline" "002-schedule-proof" "003-pinned-baseline" "004-requirements"
                                                "005-proposal" "006-red-regressions" "007-focused" "008-verification"]))
               :skill-path "dogfood/skills/clajent/skills.edn" :guidance-renderer :clajent.skills :guidance-max-chars 12000
               :history-root (str target "/" child "/raw/history")
               :role-binding {:role role :input-files pinned :candidate-files (fingerprints)
                              :material-scope {:skills-doc :pinned-contract-to-eof
                                               :tests (if (= role :requirements) :reader-section-only :full-file)}
                              :head (git/resolve-commit target "HEAD") :prompt-sha256 (dogfood.agent-attempt/sha prompt)}
               :authorization {:source :human-current-chat :session "01a15a0c-7cb2-7650-9a7c-25ab18707dfa"
                               :claude-reviews-authorized? true :provenance :caller-declared}}
        input (if (= role :review)
                (let [verification (str directory "/008-verification")
                      tested (get-in (read! (str verification "/attempt.edn")) [:target :revision])
                      tree #(git/git target "ls-tree" "-r" % "--" "src" "test" "examples" "deps.edn" "bb.edn")]
                  (assert (= (tree tested) (tree "HEAD")))
                  (assoc input :review-binding {:verification verification :tested-candidate-commit tested
                                               :candidate-files (fingerprints) :protected-tree-sha256 (dogfood.agent-attempt/sha (tree tested))
                                               :reviewed-head (git/resolve-commit target "HEAD") :supplied-file-hashes (pins paths)
                                               :material-scope {:skills-doc :pinned-contract-to-eof :tests :full-file}})) input)]
    (save! input-path input)
    (event! {:role role :stage :prepared :attempt child :input input-path :prompt-chars (count prompt) :pins pinned})
    input-path))
(defn execute! [role-text]
  (let [role (keyword role-text) input-path (str directory "/raw/" (roles role) "-input.edn")
        input (read! input-path) child (str directory "/" (roles role))
        check-pins! #(do (assert (= (get-in input [:role-binding :input-files]) (pins (keys (get-in input [:role-binding :input-files])))))
                        (assert (= (get-in input [:role-binding :candidate-files]) (fingerprints))))]
    (check-pins!)
    (try
      (dogfood.agent-attempt/-main input-path)
      (dogfood.review-pr/retain-review! child)
      (check-pins!)
      (save! (str child "/attempt.edn") (assoc (read! (str child "/attempt.edn")) :role-binding (:role-binding input)))
      (event! {:role role :stage :completed-awaiting-caller :attempt child :verdict (get (read! (str child "/review.edn")) "verdict")})
      (catch Throwable e (event! {:role role :stage :failed :attempt child :error (.getMessage e)}) (throw e)))))
(defn launch! [role-text]
  (let [role (keyword role-text) input (prepare! role)
        output (str directory "/raw/" (roles role) "-controller.edn")]
    (assert (not (.exists (io/file output))))
    (let [result (proc/run! {:argv ["bb" "-e" "(load-file \"dogfood/workflows/reader_boundary_round.clj\") (apply dogfood.reader-boundary-round/execute! *command-line-args*)" role-text]
                             :cwd target :deadline-ms 720000 :stdout-limit-bytes 524288 :stderr-limit-bytes 524288})]
      (save! output result)
      (event! {:role role :stage :controller-settled :receipt output :process (:process result) :status (:status result)})
      (prn (select-keys result [:status :process :cleanup :duration-ms]))
      (assert (= :completed (:status result)))
      (assert (= 0 (get-in result [:process :exit-code]))))))
