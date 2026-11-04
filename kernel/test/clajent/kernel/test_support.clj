(ns clajent.kernel.test-support
  "Shared test setup: a fresh in-process kernel per test with every published
   event checked against clajent.protocol.schema (and the :task/* schemas in
   clajent.protocol.schema.tasks, whether or not the tasks extension is
   loaded), temp dirs for the CLI doubles, and polling helpers."
  (:require
   [clajent.kernel.core :as core]
   [clajent.kernel.events :as events]
   [clajent.kernel.sessions :as sessions]
   [clajent.protocol.schema :as schema]
   [clajent.protocol.schema.tasks]
   [cheshire.core :as json]
   [clojure.java.io :as io]
   [clojure.test :refer [is]])
  (:import
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

;; suites run from their subproject directory; the CLI doubles are the
;; repository's own, under the root test/fixtures
(def root (.getCanonicalPath (io/file (System/getProperty "user.dir") "..")))
(def claude-double (str root "/test/fixtures/claude_duplex.py"))
(def codex-double (str root "/test/fixtures/app_server.py"))

(defn temp-dir []
  (str (Files/createTempDirectory "clajent-kernel-test-" (make-array FileAttribute 0))))

(defn double-dir
  "A temp dir holding the fixture.json a CLI double reads at startup."
  [config]
  (let [d (temp-dir)]
    (spit (io/file d "fixture.json") (json/generate-string config))
    d))

(def violations (atom []))

(defn check-events! []
  (reset! violations [])
  (reset! events/check-hook
          (fn [e] (when-let [problems (schema/explain e)]
                    (swap! violations conj {:event (:event e) :problems problems})))))

(defn start-kernel!
  "Start a kernel in this process with its own journal and, unless given
   :ext, no extensions."
  [& {:keys [journal ext]}]
  (core/start! {:port nil :journal (or journal (str (temp-dir) "/journal.edn")) :ext (or ext [])}))

(defn with-kernel
  "clojure.test fixture: fresh kernel, contract-checked events, cleanup."
  [f]
  (core/reset-state!)
  (check-events!)
  (start-kernel!)
  (try
    (f)
    (is (empty? @violations) (str "events broke the contract: " (pr-str @violations)))
    (finally
      (core/reset-state!)
      (reset! events/check-hook nil))))

(defn wait-until
  "Poll (f) every 20ms until it returns truthy or timeout-ms passes."
  [f & {:keys [timeout-ms] :or {timeout-ms 5000}}]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (or (f)
          (when (< (System/currentTimeMillis) deadline)
            (Thread/sleep 20)
            (recur))))))

(defn session [id] (get-in (events/view) [:sessions id]))

(defn events-of
  "Buffered events, optionally only these kinds and this session."
  [& {:keys [kinds id]}]
  (filter #(and (or (nil? kinds) (contains? kinds (:event %)))
                (or (nil? id) (= id (:session/id %))))
          (:events (events/read-page 0 4096))))

(defn open-claude!
  "Create a Claude session on the duplex double and wait until it is open."
  [config & {:as extra}]
  (let [{id :session/id} (sessions/create! (merge {:provider :claude :cwd (double-dir config)
                                                   :binary claude-double}
                                                  extra))]
    (wait-until #(not= :opening (:status (session id))))
    id))

(defn await-status [id pred & {:keys [timeout-ms] :or {timeout-ms 5000}}]
  (wait-until #(let [s (session id)] (when (pred (:status s)) s)) :timeout-ms timeout-ms))

(defn await-turn-result [turn-id & {:keys [timeout-ms] :or {timeout-ms 5000}}]
  (wait-until #(some (fn [e] (when (and (= :session/turn-completed (:event e)) (= turn-id (:turn/id e))) (:result e)))
                     (events-of :kinds #{:session/turn-completed}))
              :timeout-ms timeout-ms))
