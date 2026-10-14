(ns clajent.supervisor-wait-test
  (:require [clojure.test :refer :all]
            [clojure.java.io :as io]
            [clajent.core :as core]
            [clajent.session :as session]
            [clajent.internal.process :as process]
            [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.claude-duplex :as claude]
            [clajent.internal.codex-connection :as codex]
            [clajent.process-test :as fixture]
            [clajent.session-test :as opening]
            [clajent.codex-connection-test :as codex-peer]))

(defn- fault! [terminate expected calls]
  (fn [& args]
    (swap! calls inc)
    (apply terminate args)
    ;; Controlled equivalent of cleanup rethrow after stopping its owned child.
    ;; Not a public supervisor interruption or a native control request.
    (.interrupt (Thread/currentThread))
    (throw expected)))

(defn- watched-worker [daemon exited f]
  (daemon "clajent-fixture-watched-supervisor"
          (fn []
            (try (let [value (f)]
                   (deliver exited {:returned? true :flag (.isInterrupted (Thread/currentThread))})
                   value)
                 (catch Throwable error
                   (deliver exited {:error error :flag (.isInterrupted (Thread/currentThread))})
                   (throw error))))))

(deftest one-shot-supervisor-settles-after-cleanup-rethrow
  (doseq [provider [:claude :codex]]
    (fixture/with-fixture [cwd {:mode "gated"}]
      (let [expected (InterruptedException. "synthetic cleanup rethrow")
            exited (promise) calls (atom 0)
            daemon process/daemon! terminate process/terminate!]
        (with-redefs [process/terminate! (fault! terminate expected calls)
                      process/daemon! (fn [name f]
                                        (if (re-matches #"clajent-[0-9a-f-]+" name)
                                          (watched-worker daemon exited f)
                                          (daemon name f)))]
          (let [run (core/start! (fixture/request provider cwd) {:binary fixture/fixture-binary})]
            (try
              (fixture/wait-ready! cwd)
              (is (core/cancel! run))
              (let [root (deref run 5000 ::pending)
                    worker (deref exited 1000 ::pending)]
                (is (= :cancelled (:status root)))
                (is (= :cancelled (get-in root [:error :kind])))
                (is (= :transport (get-in root [:native :process-error :kind])))
                (is (and (realized? run) (= root @run)))
                (is (true? (:returned? worker)))
                (is (true? (:flag worker)))
                (is (= 1 @calls))
                (is (false? (fixture/fixture-alive? cwd)))
                (is (= :exited (get-in (core/snapshot run) [:process :phase])))
                (is (false? (get-in (core/snapshot run) [:process :alive?])))
                (is (false? (core/cancel! run))))
              (finally (core/cancel! run) (deref run 5000 nil)))))))))

(deftest owned-supervisor-settles-with-pending-reader-after-cleanup-rethrow
  (doseq [provider [:claude :codex]]
    (fixture/with-fixture [cwd {}]
      (let [req (opening/opening provider cwd)
            expected (InterruptedException. "synthetic cleanup rethrow")
            exited (promise) stdout-held (promise) release (promise)
            calls (atom 0) captured (atom nil)
            daemon process/daemon! terminate process/terminate!
            claude-open claude/open! codex-open codex/open!
            capture (fn [open opts] (let [conn (open opts)] (reset! captured conn) conn))]
        (.setExecutable (io/file (:binary req)) true)
        (with-redefs [process/terminate! (fault! terminate expected calls)
                      claude/open! #(capture claude-open %)
                      codex/open! #(capture codex-open %)
                      process/daemon! (fn [name f]
                                        (case name
                                          "clajent-stdio-stdout"
                                          (daemon name #(let [value (f)]
                                                          (deliver stdout-held true)
                                                          (deref release 5000 nil)
                                                          value))
                                          "clajent-stdio-supervisor" (watched-worker daemon exited f)
                                          (daemon name f)))]
          (let [opened (session/open! req 2000) h (:handle opened)]
            (try
              (is (= :opened (:status opened)))
              (fixture/wait-ready! cwd)
              (let [closed (session/close! h)
                    worker (deref exited 1000 ::pending)]
                (is (= :closed (:status closed)) closed)
                (is (true? (deref stdout-held 1000 false)))
                (is (realized? (:done @captured)))
                (is (true? (:returned? worker)) worker)
                (is (true? (:flag worker)) worker)
                (is (= 1 @calls))
                (is (false? (fixture/fixture-alive? cwd)))
                (is (false? (get-in closed [:connection :alive?])))
                (is (integer? (get-in closed [:connection :exit-code])))
                (is (= :local-close (get-in (session/snapshot h) [:connection :close-error :reason])))
                (is (= [{:kind :transport
                         :transport (case provider :claude :claude-duplex :codex :codex-app-server)
                         :reason :cleanup}]
                       (:diagnostics @(:state @captured))))
                (is (= closed (session/close! h)))
                (if (= :codex provider)
                  (is (= ["initialize" "initialized" "thread/start"]
                         (mapv #(get % "method") (codex-peer/seen cwd))))
                  (is (not (.exists (io/file cwd "seen.jsonl"))))))
              (finally
                (deliver release true)
                (when @captured (stdio/close! @captured))
                (when h (session/close! h))))))))))

(deftest owned-supervisor-interrupted-during-drain-still-settles-once
  (doseq [provider [:claude :codex]]
    (fixture/with-fixture [cwd {}]
      (let [req (opening/opening provider cwd)
            entered (promise) pending (promise) exited (promise)
            waits (atom []) daemon process/daemon! timed-deref deref
            interrupter (Thread. (fn []
                                   (when-let [thread (deref entered 5000 nil)]
                                     (.interrupt ^Thread thread))))]
        (.setExecutable (io/file (:binary req)) true)
        (.setDaemon interrupter true)
        (with-redefs [clojure.core/deref
                      (fn
                        ([value] (timed-deref value))
                        ([value timeout default]
                         (when (identical? value pending)
                           (swap! waits conj timeout)
                           (deliver entered (Thread/currentThread)))
                         (timed-deref value timeout default)))
                      process/daemon!
                      (fn [name f]
                        (case name
                          "clajent-stdio-supervisor" (watched-worker daemon exited f)
                          "clajent-stdio-stdout"
                          (do (daemon name f)
                              ;; Original reader still runs; only its supervisor-side
                              ;; original-promise wait view is replaced in this fixture.
                              pending)
                          (daemon name f)))]
          (let [opened (session/open! req 2000) h (:handle opened)]
            (try
              (is (= :opened (:status opened)))
              (fixture/wait-ready! cwd)
              (.start interrupter)
              (let [closed (session/close! h) worker (deref exited 1000 ::pending)]
                (.join interrupter 1000)
                (is (not (.isAlive interrupter)))
                (is (= :closed (:status closed)))
                (is (true? (:returned? worker)))
                (is (true? (:flag worker)))
                (is (= [100] @waits) "one bounded drain attempt; interruption is not a retry")
                (is (false? (get-in closed [:connection :alive?])))
                (is (false? (fixture/fixture-alive? cwd)))
                (is (= :local-close (get-in (session/snapshot h) [:connection :close-error :reason])))
                (is (= closed (session/close! h)))
                (is (= [100] @waits)))
              (finally
                (deliver pending nil)
                (when h (session/close! h))
                (.interrupt interrupter)
                (.join interrupter 1000)))))))))

(deftest early-interrupted-owned-supervisor-closes-with-first-cause-and-cleans-once
  (doseq [provider [:claude :codex] already-closed? [false true]]
    (fixture/with-fixture [cwd {}]
      (let [req (opening/opening provider cwd)
            release (promise) exited (promise) captured (atom nil) calls (atom 0)
            daemon process/daemon! terminate process/terminate!
            claude-open claude/open! codex-open codex/open!
            capture (fn [open opts] (let [conn (open opts)] (reset! captured conn) conn))]
        (.setExecutable (io/file (:binary req)) true)
        (with-redefs [claude/open! #(capture claude-open %)
                      codex/open! #(capture codex-open %)
                      process/terminate! (fn [& args] (swap! calls inc) (apply terminate args))
                      process/daemon!
                      (fn [name f]
                        (if (= name "clajent-stdio-supervisor")
                          (watched-worker daemon exited
                                          #(do (deref release 5000 nil)
                                               ;; Inject only after setup; no public worker-control API.
                                               (.interrupt (Thread/currentThread))
                                               (f)))
                          (daemon name f)))]
          (let [opened (session/open! req 2000) h (:handle opened)]
            (try
              (is (= :opened (:status opened)))
              (fixture/wait-ready! cwd)
              (is (false? (:closed? @(:state @captured))))
              (when already-closed? (stdio/close! @captured))
              (deliver release true)
              (let [worker (deref exited 5000 ::pending)
                    s (session/snapshot h)
                    closed (session/close! h)]
                (is (true? (:returned? worker)) "supervisor completes instead of escaping its poll")
                (is (true? (:flag worker)))
                (is (= 1 @calls))
                (is (realized? (:done @captured)))
                (is (= :closed (get-in s [:connection :phase])))
                (is (true? (get-in s [:connection :closed?])))
                (is (false? (get-in s [:connection :alive?])))
                (is (= {:kind (if already-closed? :cancelled :transport)
                        :transport (case provider :claude :claude-duplex :codex :codex-app-server)
                        :reason (if already-closed? :local-close :cleanup)}
                       (get-in s [:connection :close-error])))
                (is (= :closed (:status closed)))
                (is (= closed (session/close! h)))
                (is (false? (fixture/fixture-alive? cwd)))
                (is (= 1 @calls))
                (if (= :codex provider)
                  (is (= ["initialize" "initialized" "thread/start"]
                         (mapv #(get % "method") (codex-peer/seen cwd))))
                  (is (not (.exists (io/file cwd "seen.jsonl"))))))
              (finally
                (deliver release true)
                (when @captured
                  (stdio/close! @captured)
                  (when (.isAlive ^Process (:child @captured))
                    (terminate (:child @captured))))))))))))

(deftest cleanup-interruption-is-retained-even-when-flag-was-consumed
  (doseq [provider [:claude :codex]]
    (fixture/with-fixture [cwd {"hold_after_stdin" true}]
      (let [req (opening/opening provider cwd)
            exited (promise) before-fallback (promise) calls (atom 0) owned-child (atom nil)
            daemon process/daemon!
            expected (InterruptedException. "synthetic consumed cleanup interruption")]
        (.setExecutable (io/file (:binary req)) true)
        (with-redefs [process/terminate!
                      (fn [child & _]
                        (swap! calls inc)
                        (reset! owned-child child)
                        (deliver before-fallback (.isAlive ^Process child))
                        (.interrupt (Thread/currentThread))
                        (Thread/interrupted)
                        (throw expected))
                      process/daemon! (fn [name f]
                                        (if (= name "clajent-stdio-supervisor")
                                          (watched-worker daemon exited f)
                                          (daemon name f)))]
          (let [opened (session/open! req 2000) h (:handle opened)]
            (try
              (is (= :opened (:status opened)))
              (fixture/wait-ready! cwd)
              (let [closed (session/close! h) worker (deref exited 1000 ::pending)]
                (is (true? (deref before-fallback 1000 false)))
                (is (= :closed (:status closed)))
                (is (true? (:returned? worker)))
                (is (true? (:flag worker)))
                (is (= 1 @calls))
                (is (false? (get-in closed [:connection :alive?])))
                (is (false? (fixture/fixture-alive? cwd)))
                (is (= :local-close (get-in closed [:connection :close-error :reason])))
                (is (= closed (session/close! h)))
                (is (= 1 @calls)))
              (finally
                (when h (session/close! h))
                (when-let [child @owned-child]
                  (when (.isAlive ^Process child)
                    (.destroyForcibly ^Process child)
                    (.waitFor ^Process child 1000 java.util.concurrent.TimeUnit/MILLISECONDS)))))))))))
