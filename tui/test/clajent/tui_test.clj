(ns clajent.tui-test
  "The TUI, headless: key presses through update-fn against an embedded
   kernel and the CLI doubles, and what view renders."
  (:require
   [clajent.client :as a]
   [clajent.kernel.core :as core]
   [clajent.kernel.events :as events]
   [clajent.kernel.test-support :as ts]
   [clajent.tui :as tui]
   [clajent.tui.chat :as chat]
   [clajent.tui.common :as c]
   [charm.message :as msg]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]))

(def ^:dynamic *client* nil)

(defn with-tui [f]
  (core/reset-state!)
  (ts/check-events!)
  (ts/start-kernel! :ext '[clajent.kernel.ext.tasks])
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

(defn- follow
  "Run a command and feed its message back, following up to three hops (an
   op's reply can send another op)."
  [state cmd]
  (loop [s state cmd cmd n 0]
    (if (and cmd (= :cmd (:type cmd)) (< n 3))
      (let [[s next-cmd] (tui/update-fn s ((:fn cmd)))] (recur s next-cmd (inc n)))
      s)))

(defn- press
  "Press keys; run any op they send and feed its reply back."
  [state & keys]
  (reduce (fn [s k]
            (let [[s cmd] (tui/update-fn s (msg/key-press k))]
              (follow s cmd)))
          state keys))

(defn- type-text [state text] (apply press state (map str text)))

(defn- screen [state] (strip (tui/view state)))

(deftest the-tasks-screen-starts-follows-and-answers-a-task
  (let [dir (ts/double-dir {:managed true :turn_cases [{:mode "controlled" :permissions [{:id "ask-1" :input {:file_path "notes.txt"}}]}]})
        s (start dir)
        s (press s "v")]
    (is (str/includes? (screen s) "clajent tasks"))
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
    (is (str/includes? (screen s) "clajent sessions"))
    (is (= :tasks (:screen (press s "v"))))
    (is (= :sessions (:screen (press s "v" "v"))))))

(deftest moving-in-an-empty-table-is-a-no-op
  ;; charm's table scrolls past its rows on down, j, end or G when it has
  ;; none, and drawing it then failed; a fresh kernel has no tasks
  (let [s (start (ts/temp-dir))]
    (doseq [screen-key [[] ["v"]] k ["down" "j" "end" "G" "pgdown" "up" "k" "home" "g"]]
      (let [s2 (apply press s (conj screen-key k))]
        (is (string? (screen s2)) (str "view after " screen-key " " k))
        (is (zero? (:offset (if (seq screen-key) (:task-table s2) (:table s2)))))))))

;; ---------------------------------------------------------------------------
;; Chat
;; ---------------------------------------------------------------------------

(deftest the-transcript-folds-both-providers-frames
  (let [ev (fn [m] (merge {:session/id "s1"} m))
        claude (fn [queue frame] (ev {:event :session/native :provider :claude :queue queue :turn/id "t1" :frame frame}))
        c (reduce chat/fold (chat/empty-chat "s1")
                  [(ev {:event :session/turn-started :turn/id "t1" :prompt "list files" :seq 1})
                   (claude :root {:event-type "stream_event" :native {"type" "stream_event" "event" {"type" "content_block_delta" "delta" {"type" "text_delta" "text" "Look"}}}})
                   (claude :root {:event-type "stream_event" :native {"type" "stream_event" "event" {"type" "content_block_delta" "delta" {"type" "text_delta" "text" "ing"}}}})]
                  )]
    (is (= "Looking" (:streaming c)) "partials stream in")
    (let [c (reduce chat/fold c
                    [(claude :root {:event-type "assistant" :native {"message" {"content" [{"type" "text" "text" "Let me look."}
                                                                                           {"type" "tool_use" "id" "tu1" "name" "Bash" "input" {"command" "ls"}}]}}})
                     (claude :side {:event-type "user" :native {"message" {"content" [{"type" "tool_result" "tool_use_id" "tu1" "content" "a.txt\nb.txt"}]}}})
                     (ev {:event :session/approval-requested :request-id "r1" :turn/id "t1" :tool "Write" :detail "c.txt"})
                     (ev {:event :session/approval-decided :request-id "r1" :turn/id "t1" :tool "Write" :decision :allow :by "user"})
                     (ev {:event :session/turn-completed :turn/id "t1" :result {:status :completed :answer "Two files." :error nil}})])]
      (is (= [:user :assistant :tool :approval :assistant] (map :kind (:entries c))))
      (is (= "" (:streaming c)) "a complete message replaces the partials")
      (is (= {:name "Bash" :summary "ls" :result "a.txt\nb.txt"} (select-keys (nth (:entries c) 2) [:name :summary :result])))
      (is (= [:allow "user"] ((juxt :status :by) (nth (:entries c) 3))))
      (is (= "Two files." (:text (last (:entries c))))))
    (testing "codex frames"
      (let [codex (fn [method params] (ev {:event :session/native :provider :codex :queue :root :turn/id "t2" :frame {:method method :params params}}))
            c (reduce chat/fold (chat/empty-chat "s1")
                      [(codex "item/agentMessage/delta" {"delta" "Work"})
                       (codex "item/completed" {"item" {"type" "commandExecution" "id" "i1" "command" "ls -la" "aggregatedOutput" "x" "exitCode" 1}})
                       (codex "item/completed" {"item" {"type" "agentMessage" "id" "i2" "text" "Done."}})])]
        (is (= [:tool :assistant] (map :kind (:entries c))))
        (is (true? (:error? (first (:entries c)))))))
    (testing "events from another session, or already folded, change nothing"
      (is (= c (chat/fold c {:event :session/turn-started :session/id "other" :prompt "x"})))
      (is (= c (chat/fold c (ev {:event :session/turn-started :turn/id "t0" :prompt "old" :seq 1})))))))

(deftest opening-a-chat-pages-through-the-buffer
  ;; the daemon's buffer is longer than one page; tests' kernels never were
  (let [ev (fn [n] {:event :session/turn-started :session/id "s1" :turn/id (str "t" n) :prompt (str "p" n) :seq n})
        pages {0 {:events (mapv ev (range 1 257)) :has-more true :seq 256}
               256 {:events [(ev 257)] :has-more false :seq 257}}
        client {:conn (atom {:request (fn [_ {:keys [since]}] (pages (or since 0)))})}
        {:keys [chat]} ((:fn (chat/open-cmd client "s1")))]
    (is (= 257 (count (:entries chat))))
    (is (= "p257" (:text (last (:entries chat)))))))

(deftest agent-text-is-made-safe-to-draw
  (is (= "1   hello\n22  x" (c/clean "1\thello\r\n22\tx")))
  (is (= "red plain" (c/clean "\u001b[31mred\u001b[0m plain\u0007")))
  (is (= "title" (c/clean "\u001b]0;x\u0007title")))
  (let [c (reduce chat/fold (chat/empty-chat "s1")
                  [{:event :session/native :session/id "s1" :provider :claude :queue :root :turn/id "t1"
                    :frame {:event-type "assistant" :native {"message" {"content" [{"type" "tool_use" "id" "tu1" "name" "Read" "input" {"file_path" "a.txt"}}]}}}}
                   {:event :session/native :session/id "s1" :provider :claude :queue :side :turn/id "t1"
                    :frame {:event-type "user" :native {"message" {"content" [{"type" "tool_result" "tool_use_id" "tu1" "content" "1\thello"}]}}}}])
        out (strip (str/join "\n" (chat/transcript-lines {} (assoc c :expanded? true) 80)))]
    (is (str/includes? out "1   hello"))
    (is (not (str/includes? out "\t")))))

(deftest wrapping-keeps-words-and-breaks
  (is (= ["one two" "three"] (vec (chat/wrap "one two three" 8))))
  (is (= ["a" "" "b"] (vec (chat/wrap "a\n\nb" 10))))
  (is (= ["abcd" "efgh"] (vec (chat/wrap "abcdefgh" 4)))))

(defn- open-session [config]
  (let [dir (ts/double-dir config)
        {id :session/id} (a/call *client* :session/create {:provider :claude :cwd dir :binary ts/claude-double})]
    (is (ts/wait-until #(= :idle (get-in (events/view) [:sessions id :status]))))
    [id dir]))

(defn- reopen
  "Leave the chat and open it again, rebuilding the transcript from the kernel."
  [state]
  (let [s (refresh state)
        s (if (= :chat (:screen s)) (assoc s :screen :sessions) s)]
    (press (assoc s :selected-id (get-in state [:chat :session-id] (:selected-id s))) "enter")))

(deftest chat-with-a-session
  (let [[id] (open-session {:managed true :turn_cases [{:text "FOUR"}]})
        s (-> (start (ts/temp-dir)) (assoc :selected-id id) (press "enter"))]
    (is (= :chat (:screen s)))
    (is (= id (get-in s [:chat :session-id])))
    (let [s (-> (type-text s "what is 2+2?") (press "enter"))]
      (is (ts/wait-until #(= :completed (get-in (events/view) [:sessions id :last-result]))))
      (let [out (screen (reopen s))]
        (is (str/includes? out "› what is 2+2?"))
        (is (str/includes? out "FOUR"))
        (is (str/includes? out (str id)) "the footer names the session")))
    (testing "/sessions leaves, as esc does when idle"
      (is (= :sessions (:screen (-> s (type-text "/sessions") (press "enter")))))
      ;; a terminal sends escape; "esc" is only an alias when matching
      (is (= :sessions (:screen (press s "escape")))))))

(deftest approvals-replace-the-editor
  (let [[id dir] (open-session {:managed true :turn_cases [{:mode "controlled" :permissions [{:id "ask-1" :input {:file_path "notes.txt"}}]}]})
        s (-> (start dir) (assoc :selected-id id) (press "enter") (type-text "tidy") (press "enter"))]
    (is (ts/wait-until #(get-in (events/view) [:sessions id :pending "ask-1"])))
    (let [s (reopen s)]
      (is (str/includes? (screen s) "Allow "))
      (is (str/includes? (screen s) "a allow · d deny"))
      (while (seq (get-in (events/view) [:sessions id :pending]))
        (press (reopen s) "a")
        (Thread/sleep 100))
      (spit (io/file dir "finish-turn") "")
      (is (ts/wait-until #(= :idle (get-in (events/view) [:sessions id :status]))))
      (let [out (screen (reopen s))]
        (is (str/includes? out "allowed by user"))
        (is (not (str/includes? out "a allow · d deny")) "the editor is back")))))

(deftest new-opens-a-chat-in-this-directory
  (let [dir (ts/double-dir {:managed true :turn_cases [{:text "HI"}]})
        s (-> (start dir) (assoc :selected-id nil :screen :chat :chat (chat/empty-chat nil) :input (chat/editor-input))
              (type-text "/new") (press "enter"))
        id (get-in s [:chat :session-id])]
    (is (re-find #"^s-" (str id)))
    (is (= :chat (:screen s)))
    (is (ts/wait-until #(= dir (get-in (events/view) [:sessions id :cwd]))))
    (is (ts/wait-until #(get-in (events/view) [:sessions id :options])) "options are recorded once it opens")
    (is (true? (get-in (events/view) [:sessions id :options :provider-options :include-partial-messages]))
        "chat sessions stream partial text")))
