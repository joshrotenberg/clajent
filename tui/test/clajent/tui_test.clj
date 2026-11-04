(ns agent.tui-test
  "The TUI, headless: key presses through update-fn against an embedded
   kernel and the CLI doubles, and what view renders."
  (:require
   [agent.client :as a]
   [agent.kernel.core :as core]
   [agent.kernel.events :as events]
   [agent.test-support :as ts]
   [agent.tui :as tui]
   [charm.message :as msg]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]))

(def ^:dynamic *client* nil)

(defn with-tui [f]
  (core/reset-state!)
  (ts/check-events!)
  (ts/start-kernel! :ext '[agent.ext.tasks])
  (let [c (a/connect :kernel :local)]
    (try
      (is (a/await-live c 5000))
      (binding [*client* c] (f))
      (is (empty? @ts/violations) (str "events broke the contract: " (pr-str @ts/violations)))
      (finally (a/disconnect c) (core/reset-state!) (reset! events/check-hook nil)))))

(use-fixtures :each with-tui)

(defn- strip [s] (str/replace s #"\u001b\[[0-9;]*m" ""))

(defn- refresh
  "Catch the TUI up with the client, as a :changed message would."
  [state]
  (ts/wait-until #(= (events/current-seq) (:seq (a/state *client*))))
  (tui/sync-all (tui/from-client state)))

(defn- start [cwd]
  (-> (first (tui/init *client*))
      ;; never the real CLI: tasks started from the TUI use the double
      (assoc :cwd cwd :task-defaults {:binary ts/claude-double})
      (#(first (tui/update-fn % (msg/window-size 160 40))))
      refresh))

(defn- press
  "Press keys; run any op they send and feed its reply back."
  [state & keys]
  (reduce (fn [s k]
            (let [[s cmd] (tui/update-fn s (msg/key-press k))]
              (if (and cmd (= :cmd (:type cmd)))
                (first (tui/update-fn s ((:fn cmd))))
                s)))
          state keys))

(defn- type-text [state text] (apply press state (map str text)))

(defn- screen [state] (strip (tui/view state)))

(deftest the-tasks-screen-starts-follows-and-answers-a-task
  (let [dir (ts/double-dir {:managed true :turn_cases [{:mode "controlled" :permissions [{:id "ask-1" :input {:file_path "notes.txt"}}]}]})
        s (start dir)
        s (press s "v")]
    (is (str/includes? (screen s) "agent tasks"))
    (is (str/includes? (screen s) "no tasks yet"))
    (testing "n opens a new-task modal; tab picks a profile; enter twice starts it"
      (let [s (-> (press s "n") (type-text "tidy up") (press "tab"))]
        (is (str/includes? (screen s) "[edit]"))
        (let [s (-> (press s "enter") (press "enter"))
              id (:selected-task s)]
          (is (re-find #"^k-" (str id)))
          (is (= :edit (get-in (events/view) [:tasks id :spec :profile])))
          (is (= dir (get-in (events/view) [:tasks id :spec :cwd])) "tasks start in the TUI's directory")
          (testing "a waiting request shows in the detail, and a answers it"
            (is (ts/wait-until #(get-in (events/view) [:tasks id :pending "ask-1"])))
            (let [s (refresh s)]
              (is (str/includes? (screen s) "waiting for approval"))
              (is (str/includes? (screen s) "notes.txt"))
              (while (seq (get-in (events/view) [:tasks id :pending]))
                (press (refresh s) "a")
                (Thread/sleep 100))
              (spit (io/file dir "finish-turn") "")
              (is (ts/wait-until #(= :succeeded (get-in (events/view) [:tasks id :status]))))
              (let [out (screen (refresh s))]
                (is (str/includes? out "succeeded"))
                (is (str/includes? out "allow     FixtureTool \"notes.txt\" by parent"))))))))))

(deftest cancel-and-clean-up-ask-first
  (let [dir (ts/double-dir {:managed true :turn_cases [{:mode "controlled"}] :control_cases [{:complete_after_ack true}]})
        {id :task/id} (a/call *client* :task/spawn {:prompt "long" :cwd dir :binary ts/claude-double})
        base (-> (start dir) (press "v") refresh)]
    (is (ts/wait-until #(seq (get-in (events/view) [:tasks id :attempts]))))
    (let [s (press (refresh base) "c")]
      (is (str/includes? (screen s) (str "Cancel " id "?")))
      (let [s (press s "n")]
        (is (= :normal (:mode s)) "any other key keeps it")
        (is (not= :cancelled (get-in (events/view) [:tasks id :status])))))
    (press (refresh base) "c" "y")
    (is (ts/wait-until #(= :cancelled (get-in (events/view) [:tasks id :status]))))
    (let [s (press (refresh base) "x")]
      (is (str/includes? (screen s) (str "Clean up " id "?")))
      (press s "y")
      (is (ts/wait-until #(get-in (events/view) [:tasks id :cleaned-up]))))))

(deftest the-sessions-screen-still-works
  (let [s (start (ts/temp-dir))]
    (is (str/includes? (screen s) "agent sessions"))
    (is (= :tasks (:screen (press s "v"))))
    (is (= :sessions (:screen (press s "v" "v"))))))
