(ns clajent.runner-wait-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.data.json :as json]
            [clajent.core :as core]
            [clajent.claude :as claude]
            [clajent.codex :as codex]
            [clajent.internal.process :as process]
            [clajent.process-test :as fixture]))

(defn- wait-caller [run!]
  (let [outcome (promise)
        thread (Thread. ^Runnable (fn []
                                    (try (deliver outcome {:unexpected-return (run!)})
                                         (catch InterruptedException e
                                           (deliver outcome {:exception e :flag (.isInterrupted (Thread/currentThread))}))
                                         (catch Throwable e (deliver outcome {:unexpected-error e})))))]
    (.setDaemon thread true)
    (.start thread)
    {:thread thread :outcome outcome}))

(deftest synchronous-runner-arities-rethrow-original-wait-interruption
  (fixture/with-fixture [cwd {}]
    (let [native {:cwd cwd :prompt "literal"}
          common (assoc native :provider :claude)]
    (doseq [run! [#(core/run! common) #(core/run! common {})
                  #(claude/query! native) #(claude/query! native {})
                  #(codex/exec! native) #(codex/exec! native {})]]
      (let [expected (InterruptedException. "synthetic caller wait")
            calls (atom 0)
            root (reify clojure.lang.IDeref
                   (deref [_] (Thread/interrupted) (throw expected)))]
        (try
          (.interrupt (Thread/currentThread))
          (let [actual (with-redefs [process/start! (fn [& _] (swap! calls inc) root)]
                         (try (run!) (catch InterruptedException e e)))
                flag (.isInterrupted (Thread/currentThread))]
            (Thread/interrupted)
            (is (identical? expected actual))
            (is flag)
            (is (= 1 @calls)))
          (finally (Thread/interrupted))))))))

(deftest interrupted-synchronous-wait-keeps-one-owned-turn-for-explicit-collection-or-cancel
  (doseq [[provider runner] [[:claude :common] [:codex :common] [:claude :native] [:codex :native]]]
    (fixture/with-fixture [cwd {"mode" "gated"}]
      (let [captured (promise) launches (atom 0) start process/start!
            opts {:binary fixture/fixture-binary}
            request (fixture/request provider cwd)
            run! (if (= runner :common) #(core/run! request opts)
                     #(case provider
                        :claude (claude/query! (dissoc request :provider) opts)
                        :codex (codex/exec! (dissoc request :provider) opts)))
            ;; Capture the original handle only in the fixture; no recovery registry/API.
            caller (with-redefs [process/start! (fn [& args]
                                                  (swap! launches inc)
                                                  (let [handle (apply start args)]
                                                    (deliver captured handle) handle))]
                     (let [caller (wait-caller run!)]
                       (is (not= ::stuck (deref captured 2000 ::stuck)))
                       (fixture/wait-ready! cwd)
                       (.interrupt ^Thread (:thread caller))
                       caller))
            handle @captured]
        (try
          (let [result (deref (:outcome caller) 3000 ::stuck)]
            (.join ^Thread (:thread caller) 1000)
            (is (not (.isAlive ^Thread (:thread caller))))
            (is (instance? InterruptedException (:exception result)))
            (is (true? (:flag result)))
            (is (= 1 @launches))
            (is (not (realized? handle)))
            (is (fixture/fixture-alive? cwd))
            (is (= :running (:status (core/snapshot handle))))
            (is (nil? (get-in (core/snapshot handle) [:process :stop-reason])))
            (is (= (:prompt request) (:stdin (json/read-str (slurp (io/file cwd "seen.json")) :key-fn keyword)))))
          (if (= runner :common)
            (do (spit (io/file cwd "release") "")
                (let [root (deref handle 5000 ::stuck)]
                  (is (= :completed (:status root)))
                  (is (= "Terminal answer" (:text root)))
                  (is (= root @handle))
                  (is (false? (core/cancel! handle)))))
            (do (is (true? (core/cancel! handle)))
                (let [root (deref handle 5000 ::stuck)]
                  (is (= :cancelled (:status root)))
                  (is (= :cancelled (get-in root [:error :kind])))
                  (is (= root @handle)))))
          (is (not (fixture/fixture-alive? cwd)))
          (is (false? (get-in (core/snapshot handle) [:process :alive?])))
          (is (= 1 @launches))
          (finally
            (core/cancel! handle)
            (.interrupt ^Thread (:thread caller))
            (.join ^Thread (:thread caller) 1000)
            (deref handle 5000 nil)))))))
