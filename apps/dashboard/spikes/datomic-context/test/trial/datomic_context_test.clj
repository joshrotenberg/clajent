(ns trial.datomic-context-test
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is]]
            [datomic.client.api :as d]
            [trial.datomic-context :as store]))

(deftest printer-bindings-cannot-change-checkpoint-edn
  (let [value {:text "quoted \" café 😀" :facts ["one" "two"]}
        text (store/encoded value)]
    (is (= value (edn/read-string text)))
    (is (= text (binding [*print-readably* false *print-dup* true
                         *print-length* 1 *print-level* 1]
                  (store/encoded value))))))

(deftest history-checkpoint-and-tamper-detection
  (let [root (str (java.nio.file.Files/createTempDirectory "datomic-context-test-"
                   (make-array java.nio.file.attribute.FileAttribute 0)))
        s (store/open! root)]
    (try
      (store/seed! s {:id "p" :name "Fixture" :brief {:decisions ["Before"]}})
      (let [db (d/db (:conn s))
            context {:brief {:decisions ["Before"]} :text "quoted \" and λ"}
            cp (binding [*print-readably* false *print-dup* true]
                 (store/checkpoint! s db "p" context))]
        (store/replace-decision! s "p" 0 "After")
        (is (= ["Before"] (store/decisions (d/as-of (d/db (:conn s)) (:basis-t cp)) "p")))
        (is (= ["After"] (store/decisions (d/db (:conn s)) "p")))
        (is (= 3 (count (store/decision-history (d/db (:conn s)) "p" 0))))
        (let [{:keys [receipt text] :as restored} (store/read-checkpoint s (:id cp))]
          (is (= context (:context restored)))
          (is (= (:sha256 cp) (store/sha256 text)))
          (spit (:checkpoint/path receipt) "{:changed true}")
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"changed"
                (store/read-checkpoint s (:id cp))))))
      (finally (store/close! s)))))
