(ns clajent.kernel.rpc-test
  (:require
   [clajent.client.conn :as conn]
   [clajent.kernel.events :as events]
   [clajent.kernel.rpc :as rpc]
   [clajent.kernel.test-support :as ts]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing use-fixtures]])
  (:import
   (java.net ServerSocket Socket)))

(def ^:dynamic *port* nil)

(defn with-server [f]
  (let [^ServerSocket ss (rpc/start! 0)]
    (try (binding [*port* (.getLocalPort ss)] (f))
         (finally (.close ss)))))

(use-fixtures :each ts/with-kernel with-server)

(defn- error-of [c op params]
  (try (conn/request c op params) nil
       (catch clojure.lang.ExceptionInfo e (:error (ex-data e)))))

(deftest ops-and-codes
  (let [c (conn/connect :port *port*)]
    (is (= :pong (conn/request c :ping)))
    (is (= :unknown-op (:code (error-of c :nope nil))))
    (testing "params are checked against the op's declaration"
      (is (= {:code :invalid-params :unknown [:bogus]}
             (select-keys (error-of c :session/get {:session/id "x" :bogus 1}) [:code :unknown])))
      (is (= [:prompt] (:missing (error-of c :session/prompt {:session/id "x"}))))
      (is (= :invalid-params (:code (error-of c :session/prompt {:session/id "x" :prompt "p" :timeout-ms -1})))))
    (is (= :not-found (:code (error-of c :session/get {:session/id "nope"}))))
    (is (some #{:session/create} (map :id (conn/request c :ops/list))))
    (conn/close c)))

(deftest transit-and-edn-share-a-port
  (let [c (conn/connect :port *port* :codec :transit)]
    (is (= :pong (conn/request c :ping)))
    (conn/close c)))

(deftest a-bad-line-gets-an-error-and-the-connection-survives
  (with-open [s (Socket. "127.0.0.1" (int *port*))]
    (let [w (io/writer (.getOutputStream s)) r (io/reader (.getInputStream s))]
      (.write w "{:id 1 :op\n") (.flush w)
      (is (re-find #":parse-error" (.readLine r)))
      (.write w "[1 2]\n") (.flush w)
      (is (re-find #":parse-error" (.readLine r)))
      (.write w "{:id 2 :op :ping}\n") (.flush w)
      (is (= "{:id 2, :result :pong}" (.readLine r))))))

(deftest subscriptions-stream-and-resume
  (let [c (conn/connect :port *port*)]
    (testing "a new subscriber starts from a snapshot"
      (is (false? (:resumed? (conn/request c :events/subscribe {}))))
      (is (= :kernel/snapshot (:event (conn/next-event c)))))
    (events/publish! {:event :test/ping})
    (is (= :test/ping (:event (conn/next-event c))))
    (conn/close c))
  (let [since (events/current-seq)
        _ (events/publish! {:event :test/missed})
        c (conn/connect :port *port*)]
    (testing "a reconnecting subscriber gets exactly what it missed"
      (is (:resumed? (conn/request c :events/subscribe {:since since})))
      (is (= [:test/missed (inc since)] ((juxt :event :seq) (conn/next-event c)))))
    (conn/close c)))
