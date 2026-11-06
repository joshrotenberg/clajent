(ns clajent.codex-rpc-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.data.json :as json]
            [clajent.internal.codex-rpc :as rpc]
            [clajent.internal.jsonl :as jsonl])
  (:import (java.io ByteArrayInputStream)))

(defn error-data [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest app-server-envelope-fields-and-presence
  (doseq [id ["server-approval" "" -1 0 Long/MIN_VALUE Long/MAX_VALUE]]
    (let [line (json/write-str {"id" id "method" "future/request"
                                           "params" nil "extra" {"kept" true}})
          frame (rpc/parse-frame line)]
      (is (= :request (:type frame)))
      (is (= id (:id frame)))
      (is (contains? frame :params))
      (is (nil? (:params frame)))
      (is (= {"kept" true} (get-in frame [:native "extra"])))))
  (let [absent (rpc/parse-frame "{\"method\":\"future/event\",\"emittedAtMs\":123}")
        null (rpc/parse-frame "{\"method\":\"future/event\",\"params\":null}")
        result (rpc/parse-frame "{\"id\":0,\"result\":null}")]
    (is (= :notification (:type absent)))
    (is (not (contains? absent :params)))
    (is (= 123 (get-in absent [:native "emittedAtMs"])))
    (is (contains? null :params))
    (is (nil? (:params null)))
    (is (= :response (:type result)))
    (is (contains? result :result))
    (is (nil? (:result result))))
  (let [frame (rpc/parse-frame "{\"id\":\"remote\",\"error\":{\"code\":-32601,\"message\":\"unknown\",\"data\":null,\"extra\":true}}")]
    (is (= :error (:type frame)))
    (is (= "remote" (:id frame)))
    (is (= -32601 (get-in frame [:error "code"])))
    (is (contains? (:error frame) "data"))
    (is (true? (get-in frame [:error "extra"])))))

(deftest malformed-json-and-envelopes-reject-without-retaining-input
  (doseq [line ["" "{" "{} {}" "[]" "null" "{}"
                "{\"method\":null}" "{\"method\":1}" "{\"id\":0}"
                "{\"id\":null,\"result\":null}" "{\"id\":1.0,\"result\":null}"
                "{\"id\":9223372036854775808,\"result\":null}"
                "{\"id\":true,\"method\":\"approval\"}"
                "{\"id\":0,\"result\":1,\"error\":{\"code\":0,\"message\":\"x\"}}"
                "{\"method\":\"event\",\"result\":null}"
                "{\"id\":0,\"error\":null}" "{\"id\":0,\"error\":{}}"
                "{\"id\":0,\"error\":{\"code\":1.0,\"message\":\"x\"}}"
                "{\"id\":0,\"error\":{\"code\":0,\"message\":null}}"
                (str "{\"method\":\"raw" \newline "control\"}")]]
    (let [error (error-data #(rpc/parse-frame line))]
      (is (= :protocol (:kind error)) line)
      (is (= :codex-app-server (:transport error)))
      (is (keyword? (:reason error)))
      (is (not (contains? error :line)))))
  ;; An exec type envelope is deliberately not an app-server message.
  (is (= :invalid-response (:reason (error-data #(rpc/parse-frame "{\"type\":\"turn.completed\"}"))))))

(deftest out-of-order-replies-server-requests-and-unknown-notifications
  (let [router (rpc/router)
        a (rpc/register! router "first") b (rpc/register! router "second")
        input (str "{\"method\":\"future/event\",\"params\":{\"kept\":1}}\n"
                   "{\"id\":1,\"method\":\"approval/request\",\"params\":{}}\n"
                   "{\"id\":\"approval-1\",\"method\":\"approval/request\"}\n"
                   "{\"id\":\"0\",\"result\":\"wrong ID type\"}\n"
                   "{\"id\":1,\"error\":{\"code\":-1,\"message\":\"refused\",\"data\":{\"kept\":true}}}\n"
                   "{\"id\":0,\"result\":null}\n")
        read! (jsonl/frame-reader (ByteArrayInputStream. (.getBytes input "UTF-8")))
        frames (mapv #(rpc/receive! router %) (take-while some? (repeatedly read!)))]
    (is (= [0 1] [(:id a) (:id b)]))
    (is (= [:notification :request :request :unmatched-response :error :response] (mapv :type frames)))
    (is (= "approval-1" (:id (nth frames 2))))
    (is (= :ok (:status @(:reply a))))
    (is (contains? @(:reply a) :result))
    (is (nil? (:result @(:reply a))))
    (is (= :rpc-error (:status @(:reply b))))
    (is (= "second" (:method @(:reply b))))
    (is (= {"kept" true} (get-in @(:reply b) [:error "data"])))
    (is (= 0 (:pending-count (rpc/snapshot router))))
    (is (= 1 (:unmatched-response-count (rpc/snapshot router))))
    (is (= 6 (:message-count (rpc/snapshot router))))
    (is (false? (:closed? (rpc/snapshot router))))))

(deftest malformed-frame-closes-all-pending-and-first-close-wins
  (let [router (rpc/router) a (rpc/register! router "a") b (rpc/register! router "b")
        error (error-data #(rpc/receive! router "{\"id\":0}"))
        frozen (rpc/snapshot router)]
    (is (= :invalid-response (:reason error)))
    (is (= {:status :closed :id 0 :method "a" :error error} @(:reply a)))
    (is (= error (:error @(:reply b))))
    (is (= 0 (:pending-count frozen)))
    (is (true? (:closed? frozen)))
    (is (nil? (rpc/close! router {:kind :transport :reason :eof})))
    (is (= error (error-data #(rpc/register! router "late"))))
    (is (= error (error-data #(rpc/receive! router "{\"id\":0,\"result\":1}"))))
    (is (= frozen (rpc/snapshot router)))))

(deftest abandoned-and-duplicate-replies-never-rebind-a-waiter
  (let [router (rpc/router) a (rpc/register! router "a")
        error {:kind :timeout :message "Local request wait expired"}]
    (is (true? (rpc/abandon! router (:id a) error)))
    (is (= :abandoned (:status @(:reply a))))
    (is (= error (:error @(:reply a))))
    (is (nil? (rpc/abandon! router (:id a) error)))
    (let [b (rpc/register! router "b")]
      (is (= 1 (:id b)))
      (is (= :unmatched-response (:type (rpc/receive! router "{\"id\":0,\"result\":\"late\"}"))))
      (is (not (realized? (:reply b))))
      (rpc/receive! router "{\"id\":1,\"result\":\"first\"}")
      (is (= :unmatched-response (:type (rpc/receive! router "{\"id\":1,\"result\":\"duplicate\"}"))))
      (is (= "first" (:result @(:reply b)))))))

(deftest bounded-pending-capacity-and-explicit-eof-closure
  (let [router (rpc/router)
        waiters (mapv #(rpc/register! router (str "method-" %)) (range rpc/pending-limit))
        full (rpc/snapshot router)
        error {:kind :transport :transport :codex-app-server :reason :eof}]
    (is (= 64 (:pending-count full)))
    (is (= {:kind :capacity :limit 64} (error-data #(rpc/register! router "overflow"))))
    (is (= full (rpc/snapshot router)))
    (is (true? (rpc/close! router error)))
    (is (every? #(realized? (:reply %)) waiters))
    (is (every? #(= error (:error @(:reply %))) waiters))
    (is (= 0 (:pending-count (rpc/snapshot router))))))

(deftest concurrent-registration-and-close-versus-response
  (let [router (rpc/router)
        gate (promise)
        tasks (mapv (fn [n] (future @gate (rpc/register! router (str "m-" n)))) (range 16))]
    (deliver gate true)
    (let [entries (mapv #(deref % 2000 ::stuck) tasks)]
      (is (every? map? entries))
      (is (= (set (range 16)) (set (map :id entries))))
      (is (= 16 (:pending-count (rpc/snapshot router))))
      (rpc/close! router {:kind :transport :reason :eof})
      (is (every? #(realized? (:reply %)) entries))))
  (dotimes [_ 20]
    (let [router (rpc/router) request (rpc/register! router "race") gate (promise)
          error {:kind :transport :reason :eof}
          reply (future @gate (try (rpc/receive! router "{\"id\":0,\"result\":\"done\"}")
                                   (catch clojure.lang.ExceptionInfo e (ex-data e))))
          close (future @gate (rpc/close! router error))]
      (deliver gate true)
      (is (map? (deref reply 2000 ::stuck)))
      (is (= true (deref close 2000 ::stuck)))
      (let [answer (deref (:reply request) 1000 ::stuck)]
        (is (#{:ok :closed} (:status answer)))
        (is (= (if (= :ok (:status answer)) "done" error)
               (if (= :ok (:status answer)) (:result answer) (:error answer))))
        (is (= 0 (:pending-count (rpc/snapshot router))))
        (is (= answer @(:reply request)))))))
