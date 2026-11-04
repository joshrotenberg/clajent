(ns clajent.kernel.registry-test
  (:require
   [clajent.kernel.events :as events]
   [clajent.kernel.registry :as registry :refer [register!]]
   [clajent.kernel.test-support :as ts]
   [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each ts/with-kernel)

(defn- failures [id]
  (filter #(= id (:extension/id %)) (ts/events-of :kinds #{:extension/failed})))

(deftest registration-is-checked
  (is (thrown? clojure.lang.ExceptionInfo (register! :x/bad {:kind :plugin})))
  (is (thrown? clojure.lang.ExceptionInfo (register! :x/cmd {:kind :command})))
  (is (thrown? clojure.lang.ExceptionInfo (register! :x/int {:kind :interceptor :handler identity}))))

(deftest interceptors-run-in-order-and-can-veto
  (register! :x/second {:kind :interceptor :point :p :order 20 :handler #(update % :trail conj :second)})
  (register! :x/first {:kind :interceptor :point :p :order 10 :handler #(update % :trail conj :first)})
  (register! :x/unchanged {:kind :interceptor :point :p :order 15 :handler (constantly nil)})
  (is (= [:first :second] (:trail (registry/intercept :p {:trail []}))))
  (register! :x/veto {:kind :interceptor :point :p :order 12 :handler #(assoc % :veto "no")})
  (let [ctx (registry/intercept :p {:trail []})]
    (is (= "no" (:veto ctx)))
    (is (= [:first] (:trail ctx)))))

(deftest a-broken-interceptor-is-skipped-and-reported
  (register! :x/throws {:kind :interceptor :point :p :order 1 :handler (fn [_] (throw (ex-info "boom" {})))})
  (register! :x/slow {:kind :interceptor :point :p :order 2 :timeout-ms 50 :handler (fn [c] (Thread/sleep 500) c)})
  (register! :x/bad-return {:kind :interceptor :point :p :order 3 :handler (constantly 42)})
  (register! :x/good {:kind :interceptor :point :p :order 4 :handler #(assoc % :ok true)})
  (is (:ok (registry/intercept :p {})))
  (is (= :exception (:reason (first (failures :x/throws)))))
  (is (= :timeout (:reason (first (failures :x/slow)))))
  (is (= :bad-return (:reason (first (failures :x/bad-return))))))

(deftest observers-see-matching-events-and-can-be-replaced
  (let [seen (atom [])]
    (register! :x/obs {:kind :observer :on #{:test/ping} :observe #(swap! seen conj [:v1 (:n %)])})
    (events/publish! {:event :test/ping :n 1})
    (events/publish! {:event :test/other :n 2})
    (is (ts/wait-until #(= [[:v1 1]] @seen)))
    (register! :x/obs {:kind :observer :on #{:test/ping} :observe #(swap! seen conj [:v2 (:n %)])})
    (events/publish! {:event :test/ping :n 3})
    (is (ts/wait-until #(= [:v2 3] (last @seen))))
    (testing "a throwing observer is reported and keeps running"
      (register! :x/obs {:kind :observer :on #{:test/ping} :observe (fn [_] (throw (ex-info "bad" {})))})
      (events/publish! {:event :test/ping :n 4})
      (is (ts/wait-until #(seq (failures :x/obs)))))
    (registry/unregister! :x/obs)
    (is (nil? (registry/lookup :x/obs)))))

(deftest registry-changes-are-events
  (register! :x/cmd {:kind :command :handler (fn [_ _] :ok)})
  (register! :x/cmd {:kind :command :handler (fn [_ _] :ok2)})
  (registry/unregister! :x/cmd)
  (is (= [:added :replaced :removed]
         (map :change (filter #(= :x/cmd (:extension/id %)) (ts/events-of :kinds #{:registry/changed}))))))
