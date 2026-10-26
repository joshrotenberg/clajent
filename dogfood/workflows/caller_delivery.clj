(ns dogfood.caller-delivery
  "Concrete two-script continuation after the failed PR22 procedure experiments.
  The caller supplies judgment between invocations; no automatic retry or merge."
  (:require [clajent.git :as git] [clojure.edn :as edn]
            [clojure.java.io :as io] [clojure.string :as str]))
(load-file "dogfood/workflows/agent_attempt.clj")
(load-file "dogfood/workflows/review_pr.clj")
(def source-path *file*)
(def target (.getCanonicalPath (io/file ".")))
(def verification "dogfood/attempts/009/021-verification")
(defn read! [path] (edn/read-string (slurp path :encoding "UTF-8")))
(defn save! [path value] (dogfood.agent-attempt/save! path value))
(defn sha [path] (dogfood.agent-attempt/sha (slurp path :encoding "UTF-8")))
(defn source-tree [rev] (git/git target "ls-tree" "-r" rev "--" "src" "test" "examples" "deps.edn" "bb.edn"))
(defn supplied-paths []
  (vec (distinct (concat (:paths (read! "dogfood/attempts/009/022-review/config.edn"))
                         [source-path "dogfood/workflows/review_pr.clj" "dogfood/workflows/agent_attempt.clj"
                          "dogfood/workflows/bind_pr.clj" "dogfood/plans/executable-work.edn"
                          "src/clajent/gh.clj" "docs/WORK-LOG.md"
                          "dogfood/workflows/recovery_admission_checks.clj"]))))
(defn pins [] (into {} (map (fn [p] [p (sha p)]) (supplied-paths))))
(defn current-pins [paths] (into {} (map (fn [p] [p (sha p)]) paths)))

(defn init! [directory config]
  (let [verification (or (:verification config) verification)
        tested (get-in (read! (str verification "/attempt.edn")) [:target :revision])
        current-tree (source-tree "HEAD")
        restart-proofs
        (mapv (fn [attempt]
                (let [d (str "dogfood/attempts/009/" attempt)
                      m (read! (str d "/attempt.edn")) r (read! (str d "/raw/root.edn"))
                      rev (get-in m [:target :revision])]
                  (assert (= :completed (:status r)))
                  (assert (= current-tree (source-tree rev)))
                  (assert (get-in r [:value :candidate-unchanged?]))
                  (assert (= (get-in m [:intent :fixture-sha256])
                             (sha (str d "/fixture.clj"))
                             (sha "dogfood/workflows/schedule_restart_fixture.clj")))
                  {:attempt attempt :source-commit rev :exact-protected-tree? true
                   :fixture-sha256 (get-in m [:intent :fixture-sha256])
                   :tree-sha256 (dogfood.agent-attempt/sha (source-tree rev))}))
              (or (:restart-attempts config) ["019-reviewed-restart-bb" "020-reviewed-restart-jvm"]))
        _ (assert (= current-tree (source-tree tested)))
        input {:scope :caller-steered-product-delivery :issue 9 :pr 22
               :verification verification :delivery-scope (:scope config) :selected-lessons (:lessons config)
               :selected-evidence-paths (vec (:evidence-paths config))
               :prior-failed-programs ["009/023-executable-run" "009/027-executable-run"]
               :prior-source-review "009/029-review"
               :completed-advice ["009/024-procedure-audit" "009/028-procedure-audit"]
               :never-launched ["009/025-review" "009/026-evidence-audit" "009/030-evidence-audit"]
               :source-attempt (or (:source-attempt config) "009/029-review")
               :evidence-attempt (or (:evidence-attempt config) "009/030-evidence-audit")
               :phases [:source-review :caller-disposition :evidence-review :caller-disposition
                        :source-binding :pre-ready-admission :mark-ready :final-admission
                        :merge :postmerge-verification :retrospective]
               :limits "Experimental parent success is not claimed. Caller records each manual stage; model verdicts are not host failures."
               :authorization {:source :human-current-chat :provenance :caller-declared
                               :session "01a15a0c-7cb2-7650-9a7c-25ab18707dfa"
                               :claude-reviews-authorized? true
                               :text "Approve all sends to claude for the session"}}]
    (java.nio.file.Files/createDirectory (.toPath (io/file directory))
                                        (make-array java.nio.file.attribute.FileAttribute 0))
    (spit (str directory "/workflow.clj") (slurp source-path) :encoding "UTF-8")
    (save! (str directory "/inputs.edn") input)
    (save! (str directory "/checks.edn")
           {:verification verification :actual-tested-commit tested :source-files 187
            :exact-protected-tree? true :restart-proofs restart-proofs})
    (save! (str directory "/attempt.edn")
           {:format :clajent.attempt/v1 :id (str "009-" (.getName (io/file directory))) :issue 9 :phase :settled
            :target {:revision (git/resolve-commit target "HEAD")}
            :pins (merge (pins) (current-pins (:evidence-paths config)))
            :intent {:workflow-path "workflow.clj" :workflow-sha256 (sha source-path)
                     :inputs-path "inputs.edn" :inputs-sha256 (sha (str directory "/inputs.edn"))}
            :stages [] :outcome {:acceptance :pending :integration :not-integrated} :lessons ["lessons.md"]})
    (prn {:initialized directory :provider-starts 0 :restart-proofs-bound true})))

(defn phase! [directory phase]
  (let [m (read! (str directory "/attempt.edn")) input (read! (str directory "/inputs.edn"))
        _ (assert (= (:pins m) (current-pins (keys (:pins m)))) "Supplied source or procedure changed; reconcile before launch")
        _ (assert (= (source-tree "HEAD") (source-tree (:actual-tested-commit (read! (str directory "/checks.edn"))))))
        verification (or (:verification input) verification)
        source-child (str "dogfood/attempts/" (:source-attempt input))
        old (assoc (read! "dogfood/attempts/009/022-review/config.edn") :verification verification)
        source? (= "source" phase)
        _ (assert (contains? #{"source" "evidence"} phase))
        attempt (if source? (:source-attempt input) (:evidence-attempt input))
        child (str "dogfood/attempts/" attempt)
        _ (assert (not (.exists (io/file child))) "Existing/unknown child is never relaunched")
        extra (if source? ["dogfood/workflows/review_pr.clj" "dogfood/workflows/bind_pr.clj"
                          "src/clajent/gh.clj"
                          "dogfood/workflows/recovery_admission_checks.clj"]
                  [source-path (str directory "/attempt.edn") (str directory "/inputs.edn") (str directory "/checks.edn")
                   (str directory "/caller-stages.edn") (str directory "/raw/controller-source.edn")
                   (str source-child "/review.edn")
                   (str source-child "/disposition.edn")
                   "dogfood/attempts/009/028-procedure-audit/disposition.edn"])
        _ (when-not source?
            (assert (= "approve" (get (read! (str source-child "/review.edn")) "verdict")))
            (assert (:accepted? (read! (str source-child "/disposition.edn")))))
        config (assoc old :attempt attempt :authorization (:authorization input)
                      :library-revision (git/resolve-commit target "HEAD")
                      :lessons (vec (distinct (concat (:lessons old) (:selected-lessons input))))
                      :previous-attempts (vec (distinct (concat (:previous-attempts old)
                                                               ["009/029-review" "009/034-focused-fixed"
                                                                "009/035-restart-bb" "009/036-restart-jvm"
                                                                "009/037-verification"])))
                      :paths (vec (distinct (concat (:paths old) extra (:selected-evidence-paths input))))
                      :scope (str (if source? "Review actual product recovery source correctness and release helpers."
                                      "Independently audit evidence sufficiency for product acceptance and this actual delivery record.")
                                  " Experimental023/027 programs failed and remain unaccepted. Do not demand a general recovery framework or treat their success as product acceptance. Current caller-steered continuation records manual obligations explicitly. No CI is configured; its absence is acknowledged rather than labeled green. Existing human authorization covers reviews/owned integration. " (or (:delivery-scope input) (:scope old))))
        config-path (str directory "/raw/" phase "-config.edn")
        request-path (str directory "/raw/" phase "-input.edn")]
    (assert (not (.exists (io/file config-path))))
    (save! config-path config)
    (dogfood.review-pr/prepare! config-path request-path)
    (save! request-path (assoc (read! request-path) :model "sonnet" :timeout-ms 600000
                              :provider-options {:tools [] :permission-mode "dontAsk" :max-turns 3
                                                 :effort "high" :max-budget-usd 4
                                                 :strict-mcp-config true :mcp-config ["{\"mcpServers\":{}}"]}))
    (save! (str directory "/attempt.edn") (assoc m :phase :running :active-child attempt))
    (dogfood.agent-attempt/-main request-path)
    (dogfood.review-pr/retain-review! child)
    (assert (= (:pins m) (current-pins (keys (:pins m)))))
    (let [review (read! (str child "/review.edn")) r {:phase phase :attempt attempt :host :completed
                                                     :provider :completed :verdict (get review "verdict")
                                                     :state :awaiting-caller-disposition}]
      (save! (str directory "/attempt.edn")
             (-> m (update :stages conj r) (assoc :phase :settled :outcome r)))
      (prn r))))

(defn -main [directory phase & [config-path]]
  (if (= phase "init") (init! directory (if config-path (read! config-path) {})) (phase! directory phase)))
