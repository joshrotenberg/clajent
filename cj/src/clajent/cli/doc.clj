(ns clajent.cli.doc
  "cj doc for library namespaces and vars on the classpath. Requiring the
  namespace is the only side effect; clajent namespaces start nothing on require."
  (:require [clajent.cli.skills :as skills]
            [clojure.string :as str]))

(defn- missing?
  "True when e says ns-sym itself is not on the classpath, as opposed to a load
  failure inside it (which may name a different missing namespace)."
  [ns-sym ^Throwable e]
  (let [path (-> (str ns-sym) (str/replace "." "/") (str/replace "-" "_"))]
    (boolean (some #(and (instance? java.io.FileNotFoundException %)
                         (str/includes? (str (ex-message %)) (str "locate " path)))
                   (take-while some? (iterate ex-cause e))))))

(defn- load-ns! [ns-sym]
  (try
    (require ns-sym)
    (the-ns ns-sym)
    (catch Exception e
      (if (missing? ns-sym e)
        (throw (ex-info (str "No recipe or namespace named " ns-sym)
                        {:kind :not-found :hint "cj run lists recipes"}))
        (throw (ex-info (str "Could not load " ns-sym ": " (ex-message e))
                        {:kind :load-error :namespace ns-sym} e))))))

(defn- first-line [text]
  (some-> text str/trim str/split-lines first str/trim))

(defn ns-doc
  "Text for a namespace: its name and docstring, then its public vars with the
  first line of each docstring."
  [ns-sym]
  (let [the-ns (load-ns! ns-sym)
        publics (sort-by key (ns-publics the-ns))
        width (apply max 0 (map (comp count str key) publics))]
    (str/join "\n\n"
              (remove str/blank?
                      [(str ns-sym)
                       (some-> (:doc (meta the-ns)) skills/dedent)
                       (str/join "\n"
                                 (for [[sym v] publics]
                                   (str/trimr (str "  " sym (apply str (repeat (- width (count (str sym))) " "))
                                                   "  " (or (first-line (:doc (meta v))) "")))))]))))

(defn var-doc
  "Text for a var: its qualified name, arglists and docstring."
  [ns-sym var-sym]
  (let [the-ns (load-ns! ns-sym)
        v (or (get (ns-publics the-ns) var-sym)
              (throw (ex-info (str "No var " ns-sym "/" var-sym)
                              {:kind :not-found :hint (str "cj doc " ns-sym)})))
        m (meta v)]
    (str/join "\n\n"
              (remove str/blank?
                      [(str ns-sym "/" var-sym (when (:macro m) " (macro)"))
                       (str/join "\n" (for [args (:arglists m)] (str "  " (pr-str (cons var-sym args)))))
                       (some-> (:doc m) skills/dedent)]))))

(defn library-doc
  "Text for \"ns\", \"ns/var\", or \"ns.var\" when no namespace has the full
  dotted name (so clajent.claude.query! finds clajent.claude/query!)."
  [target]
  (let [sym (symbol target)]
    (if (namespace sym)
      (var-doc (symbol (namespace sym)) (symbol (name sym)))
      (try
        (ns-doc sym)
        (catch clojure.lang.ExceptionInfo e
          (let [i (str/last-index-of target ".")]
            (if (and (= :not-found (:kind (ex-data e))) i (pos? i))
              (try
                (var-doc (symbol (subs target 0 i)) (symbol (subs target (inc i))))
                (catch clojure.lang.ExceptionInfo fallback
                  (throw (if (= :not-found (:kind (ex-data fallback))) e fallback))))
              (throw e))))))))
