(ns lab.code-checks
  "Named caller checks tied to a retained candidate. No agent-reported test claims."
  (:refer-clojure :exclude [run!])
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [lab.code-candidate :as candidate]
            [lab.code-process :as process])
  (:import (java.nio.file Files StandardCopyOption)
           (java.nio.file.attribute FileAttribute)
           (java.security MessageDigest)))

(def catalog
  {:dashboard/test {:argv ["bb" "dashboard:test"] :timeout-ms 300000 :max-output-bytes 1048576
                    :output-paths [".cpcache/" "apps/dashboard/.cpcache/"]}
   :dashboard/build {:argv ["bb" "dashboard:build"] :timeout-ms 900000 :max-output-bytes 2097152
                     :output-paths [".cpcache/" "apps/dashboard/.cpcache/" "apps/dashboard/.shadow-cljs/"
                                    "apps/dashboard/resources/public/electric_starter_app/js/"
                                    "apps/dashboard/resources/electric-manifest.edn" "apps/dashboard/target/"]}
   :library/jvm-test {:argv ["clojure" "-Srepro" "-M:test"] :timeout-ms 300000 :max-output-bytes 1048576
                      :output-paths [".cpcache/"]}
   :library/bb-test {:argv ["bb" "test"] :timeout-ms 300000 :max-output-bytes 1048576 :output-paths []}})

(defn- command-spec [command]
  (merge {:output-paths []} (select-keys command [:argv :timeout-ms :max-output-bytes :output-paths])))

(defn- permitted-output? [paths path]
  (some #(if (str/ends-with? % "/") (str/starts-with? path %) (= path %)) paths))

(defn- clean-source? [checkout output-paths]
  (let [capture (candidate/capture! checkout)]
    (and (= :unchanged (:status capture))
         (every? #(permitted-output? output-paths %) (:ignored-paths capture)))))

(defn- paths! [source directory evidence-directory]
  (let [paths (mapv #(do
                       (when-not (and (string? %) (.isAbsolute (io/file %)))
                         (throw (ex-info "Use absolute verification and evidence paths." {:reason :invalid-directory})))
                       (.toPath (.getCanonicalFile (io/file %))))
                   [(:repository source) (:directory source) directory evidence-directory])
        [repository candidate verification evidence] paths
        overlap? (fn [a b] (or (.startsWith a b) (.startsWith b a)))]
    (when (some (fn [[a b]] (overlap? a b))
                [[repository verification] [repository evidence] [candidate verification]
                 [candidate evidence] [verification evidence]])
      (throw (ex-info "Verification and evidence must be separate from source checkouts and each other."
                      {:reason :invalid-directory})))
    (when (or (.exists (.toFile verification)) (.exists (.toFile evidence)))
      (throw (ex-info "Verification and evidence directories must be new." {:reason :invalid-directory})))
    [(str verification) (str evidence)]))

(defn- hash-file [file]
  (let [digest (MessageDigest/getInstance "SHA-256")]
    (with-open [in (io/input-stream file)]
      (let [buffer (byte-array 8192)]
        (loop [] (let [n (.read in buffer)]
                   (when (pos? n) (.update digest buffer 0 n) (recur))))))
    (apply str (map #(format "%02x" (bit-and 255 %)) (.digest digest)))))

(defn- save! [directory evidence]
  (let [tmp (io/file directory "checks.edn.tmp") target (io/file directory "checks.edn")]
    (spit tmp (pr-str evidence))
    (Files/move (.toPath tmp) (.toPath target)
                (into-array StandardCopyOption [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING])))
  evidence)

(defn assert-passed!
  "Validate caller-owned evidence and its retained logs/check checkout against the
  current trusted catalog. Never accept evidence supplied by a browser or model."
  ([source retained evidence] (assert-passed! source retained evidence catalog))
  ([source retained evidence commands]
   (candidate/assert-retained! source retained)
   (when-not (and (= :passed (:status evidence))
                  (= (select-keys retained [:base :tree :commit :ref]) (:candidate evidence))
                  (= (:commit retained) (get-in evidence [:checkout :base]))
                  (= (get-in source [:task :checks]) (mapv :name (:checks evidence)))
                  (every? #(let [expected (command-spec (get commands (:name %)))]
                             (and (= expected (:command %))
                                  (= (dissoc expected :output-paths)
                                     (select-keys % [:argv :timeout-ms :max-output-bytes]))
                                  (= :passed (:status %)) (zero? (:exit %))
                                  (= :unchanged (:source-after %))
                                  (= (:log-sha256 %) (hash-file (:log %))))) (:checks evidence))
                  (clean-source? (:checkout evidence) (mapcat #(get-in % [:command :output-paths]) (:checks evidence))))
     (throw (ex-info "Check evidence is failed, stale or incomplete." {:reason :invalid-check-evidence})))
   evidence))

(defn run!
  "Run task's named checks in a fresh captured-tree checkout. Catalog overrides
  are for trusted caller fixtures only, never task input. Stop on first failure.
  Retain checkout and bounded logs even after failure; never retry automatically."
  ([source retained options] (run! source retained options catalog))
  ([source retained {:keys [directory evidence-directory]} commands]
   (let [[directory evidence-directory] (paths! source directory evidence-directory)
         names (get-in source [:task :checks])
         _ (doseq [name names]
             (when-not (get commands name)
               (throw (ex-info "Unknown caller check." {:reason :unknown-check :name name}))))
         _ (candidate/assert-retained! source retained)
         _ (Files/createDirectory (.toPath (io/file evidence-directory)) (make-array FileAttribute 0))
         checkout (candidate/verification-checkout! source retained directory)
         _ (when-not (clean-source? checkout [])
             (throw (ex-info "Fresh verification checkout has unexpected ignored outputs." {:reason :unexpected-output})))
         initial {:status :running :candidate (select-keys retained [:base :tree :commit :ref])
                  :checkout checkout :checks [] :started-at (str (java.time.Instant/now))}]
     (save! evidence-directory initial)
     (loop [remaining names evidence initial]
       (if-let [name (first remaining)]
         (let [command (command-spec (get commands name))
               log (.getAbsolutePath (io/file evidence-directory (str (count (:checks evidence)) ".log")))
               result (assoc (process/run! (assoc command :cwd (:directory checkout) :log log))
                             :name name :command command :log-sha256 (hash-file log))
               source-check (try
                              (candidate/assert-retained! source retained)
                              (if (clean-source? checkout (concat (:output-paths command)
                                                (mapcat #(get-in % [:command :output-paths]) (:checks evidence))))
                                :unchanged :mutated)
                              (catch Exception e {:reason (or (:reason (ex-data e)) :inspection-failed)
                                                  :message (.getMessage e)}))
               result (assoc result :source-after source-check)
               passed? (and (= :passed (:status result)) (= :unchanged source-check))
               updated (-> evidence (update :checks conj result)
                           (assoc :status (if passed? :running :failed)))]
           (save! evidence-directory updated)
           (if passed? (recur (next remaining) updated) updated))
         (save! evidence-directory (assoc evidence :status :passed :finished-at (str (java.time.Instant/now)))))))))
