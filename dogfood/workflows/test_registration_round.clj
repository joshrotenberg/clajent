(ns dogfood.test-registration-round
  "Concrete final experiment phases; caller owns changes and publication."
  (:require [clajent.git :as git] [clajent.proc :as proc] [clajent.skills :as skills]
            [clojure.java.io :as io] [clojure.string :as str]))
(load-file "dogfood/workflows/agent_attempt.clj")
(load-file "dogfood/workflows/review_pr.clj")
(def directory "dogfood/attempts/executable-work/003")
(def target (.getCanonicalPath (io/file ".")))
(def plan "dogfood/plans/test-registration.edn")
(def roles {:requirements "002-requirements" :proposal "003-proposal" :review "006-review"})
(def lessons ["dogfood/attempts/executable-work/002/lessons.md"
              "dogfood/attempts/executable-work/002/007-focused/lessons.md"
              "dogfood/attempts/009/049-caller-steered-host-delivery/lessons.md"])
(def read! dogfood.agent-attempt/read!)
(def save! dogfood.agent-attempt/save!)
(defn sha [p] (dogfood.agent-attempt/sha (slurp p :encoding "UTF-8")))
(defn pins [paths] (into {} (map (fn [p] [p (sha p)]) paths)))
(defn fingerprints [] (dogfood.integrate-pr/fingerprints target))
(defn event! [x]
  (let [p (str directory "/round.edn") prior (if (.exists (io/file p)) (read! p) {:round 3 :events []})]
    (save! p (update prior :events conj (assoc x :recorded-at (dogfood.agent-attempt/now))))))
(defn disposition! [attempt]
  (let [d (read! (str directory "/" attempt "/disposition.edn"))]
    (assert (:accepted? d))
    (assert (= (:review-sha256 d) (sha (str directory "/" attempt "/review.edn"))))
    (assert (= (:accepted-source d) (fingerprints)))))
(defn predecessor! [role]
  (doseq [{:keys [path sha256]} (:evidence (read! (str directory "/baseline-summary.edn")))]
    (assert (= sha256 (sha path)) "Baseline summary evidence changed"))
  (case role
    :requirements (doseq [a ["001-baseline" "007-selection-baseline"]]
                    (assert (= :failed-as-expected (:status (read! (str directory "/" a "/summary.edn"))))))
    :proposal (disposition! "002-requirements")
    :review (let [r (read! (str directory "/005-verification/raw/root.edn"))
                  focused (read! (str directory "/004-focused/raw/root.edn"))]
              (disposition! "003-proposal")
              (assert (= :completed (:status focused)))
              (assert (= (fingerprints) (get-in focused [:value :candidate-files])))
              (assert (= :completed (:status r)))
              (assert (= :checks-passed (get-in r [:value :state])))
              (assert (= (fingerprints) (get-in r [:value :candidate-files]))))))
(defn numbered [p]
  (str "\nFILE " p " [FULL FILE, SHA256 " (sha p) "]\n"
       (str/join "\n" (map-indexed #(str (inc %1) ": " %2) (str/split-lines (slurp p)))) "\n"))
(defn prepare! [role]
  (assert (contains? roles role)) (predecessor! role)
  (let [child (str directory "/" (roles role)) input-path (str directory "/raw/" (roles role) "-input.edn")
        _ (assert (not (.exists (io/file child))) "Never replay started/unknown child")
        _ (assert (not (.exists (io/file input-path))) "Reconcile prepared input")
        paths (vec (concat ["test/clajent/skills_test.clj" "test/clajent/tools_test_support.clj"
                            plan
                            "dogfood/workflows/test_registration_probe.clj"
                            "dogfood/workflows/registration_selection_probe.clj"
                            (str directory "/baseline-summary.edn")]
                           (when (= role :requirements) ["dogfood/workflows/test_registration_round.clj" "dogfood/workflows/prepare_registration_checks.clj"])
                           (when (= role :proposal) [(str directory "/002-requirements/acceptance.edn")])
                           (when (= role :review) [(str directory "/005-verification/summary.edn")
                                                  (str directory "/004-focused/summary.edn")
                                                  (str directory "/002-requirements/acceptance.edn")
                                                  (str directory "/003-proposal/application-summary.edn")]) lessons))
        contract (if (= role :proposal)
                   "Return exactly JSON with quoted keys: {verdict:approve|changes-requested,findings:[],executed_checks:false,edits:[{file,before,after,purpose}],rationale}. Propose minimal exact-before/exact-after edits ONLY for test/clajent/skills_test.clj. Preserve all existing assertion bodies/coverage except proven mistakes; test declaration parenthesis changes and an effective future regression guard are expected. approve means proposed edits, not product completion."
                   "Return exactly JSON with quoted keys: {verdict:approve|changes-requested,findings:[{severity:high|medium|low,file,line,problem,recommendation}],executed_checks:false,rationale}. Requirements audits procedure/order/acceptance, review audits actual candidate/evidence.")
        prompt (str "Clajent round3 role " (name role) ". Read-only supplied material; tools disabled. Never delegate, mutate, publish, or claim executed checks. " contract
                    "\nReal finding:17 source deftests, only12 load-time registered on fresh BB/JVM. Five missing tests targeted before any namespace run execute0tests; a registry snapshot executes12tests227assertions. Default first/second namespace runs nevertheless each execute17tests277assertions in the observed environment. Do not claim these default suites skipped tests; the defect is declaration/load-time/targeted selection behavior. Correct nesting and add an order-independent meaningful guard. No src/API/example/dependency changes. No new framework.\n"
                    "Caller authors procedure, applies edits and owns acceptance. Full verification before independent review; source fingerprints must match. Separate invocations allow inspection, not automatic restart/replay. Actual-vs-hypothetical steering and unfavorable evidence retained. Native host permissions, absolute cwd and assertions explicit.\nHEAD " (git/resolve-commit target "HEAD") " BASE " (git/resolve-commit target "origin/main")
                    "\nEXPLICIT FULL CURRENT FILES AND SELECTED LESSONS\n" (apply str (map numbered paths)))
        guide "dogfood/skills/clajent/skills.edn"
        loaded (skills/read-file (.getCanonicalPath (io/file guide)))
        rendered (skills/render (skills/select [(:definition loaded)] {:namespaces ['clajent.skills]}) {:max-chars 12000})
        _ (assert (:complete? rendered))
        _ (assert (<= (+ (count prompt) (:chars rendered) 64) 60000) (str "Combined chars: " (+ (count prompt) (:chars rendered) 64)))
        pinned (pins (vec (distinct (concat paths [guide "dogfood/workflows/test_registration_round.clj" "dogfood/workflows/agent_attempt.clj"]))))
        input {:issue 25 :id (str "round3-" (roles role)) :attempt-dir (str target "/" child) :target target :library-root target
               :provider :claude :model "sonnet" :timeout-ms 600000
               :provider-options {:tools [] :permission-mode "dontAsk" :max-turns 3 :effort "high" :max-budget-usd 4
                                  :strict-mcp-config true :mcp-config ["{\"mcpServers\":{}}"]}
               :goal (str "Round3 " (name role)) :scope :skills-test-registration :prompt prompt :allowed-writes []
               :previous-attempts ["executable-work/002/009-review" "executable-work/003/001-baseline" "executable-work/003/007-selection-baseline"]
               :skill-path guide :guidance-renderer :clajent.skills :guidance-max-chars 12000
               :history-root (str target "/" child "/raw/history")
               :role-binding {:role role :input-files pinned :candidate-files (fingerprints) :material-scope :explicit-full-files
                              :head (git/resolve-commit target "HEAD") :prompt-sha256 (dogfood.agent-attempt/sha prompt)}
               :authorization {:source :human-current-chat :session "01a15a0c-7cb2-7650-9a7c-25ab18707dfa" :claude-reviews-authorized? true :provenance :caller-declared}}
        input (if (= role :review)
                (let [verification (str directory "/005-verification")
                      tested (get-in (read! (str verification "/attempt.edn")) [:target :revision])
                      tree #(git/git target "ls-tree" "-r" % "--" "src" "test" "examples" "deps.edn" "bb.edn")]
                  (assert (= (tree tested) (tree "HEAD")))
                  (assoc input :review-binding {:verification verification :tested-candidate-commit tested
                                               :candidate-files (fingerprints) :protected-tree-sha256 (dogfood.agent-attempt/sha (tree tested))
                                               :reviewed-head (git/resolve-commit target "HEAD") :supplied-file-hashes (pins paths) :material-scope :explicit-full-files})) input)]
    (save! input-path input)
    (event! {:role role :stage :prepared :attempt child :input input-path :prompt-chars (count prompt) :pins pinned}) input-path))
(defn execute! [role-text]
  (let [role (keyword role-text) _ (assert (contains? roles role))
        path (str directory "/raw/" (roles role) "-input.edn") input (read! path) child (str directory "/" (roles role))
        check! #(do (assert (= (get-in input [:role-binding :input-files]) (pins (keys (get-in input [:role-binding :input-files])))))
                    (assert (= (get-in input [:role-binding :candidate-files]) (fingerprints))))]
    (check!)
    (try (dogfood.agent-attempt/-main path) (dogfood.review-pr/retain-review! child) (check!)
         (save! (str child "/attempt.edn") (assoc (read! (str child "/attempt.edn")) :role-binding (:role-binding input)))
         (event! {:role role :stage :completed-awaiting-caller :attempt child :verdict (get (read! (str child "/review.edn")) "verdict")})
         (catch Throwable e (event! {:role role :stage :failed :attempt child :error (.getMessage e)}) (throw e)))))
(defn launch! [role-text]
  (let [role (keyword role-text) _ (prepare! role) output (str directory "/raw/" (roles role) "-controller.edn")
        _ (assert (not (.exists (io/file output))))
        result (proc/run! {:argv ["bb" "-e" "(load-file \"dogfood/workflows/test_registration_round.clj\") (apply dogfood.test-registration-round/execute! *command-line-args*)" role-text]
                          :cwd target :deadline-ms 720000 :stdout-limit-bytes 524288 :stderr-limit-bytes 524288})]
    (save! output result)
    (event! {:role role :stage :controller-settled :receipt output :process (:process result) :status (:status result)})
    (prn (select-keys result [:status :process :cleanup :duration-ms]))
    (assert (= :completed (:status result))) (assert (= 0 (get-in result [:process :exit-code])))))
