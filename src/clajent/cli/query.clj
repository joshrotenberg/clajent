(ns clajent.cli.query
  "Smaller cj output. trim drops what cj run and cj resume leave out of a
  recipe's result unless --raw. compile-expr turns an EXPR, the argument of cj edn
  and of -q on cj run, cj resume, cj doctor and cj config, into a function of
  the value bound to %, evaluated in cj.user with cj eval's aliases. text
  renders a value as EDN, JSON, lines or a table. edn-command is cj edn."
  (:require [clajent.cli.api :as api]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [clojure.walk :as walk]))

(def usage
  "cj edn EXPR [FILE] [--json|--lines|--table]

Read one EDN value from FILE, or stdin when FILE is absent or -, evaluate
EXPR with the value bound to % in cj.user (cj eval's aliases and cwd), and
print the result as EDN. --json prints JSON, --lines one item per line (a
string as it is, anything else as EDN), and --table a map or a seq of maps
as aligned columns. An EXPR that does not read or compile, or fails on the
value, is :invalid-input.

  cj run review-pr 42 | cj edn '(map #(get % \"summary\") (get-in % [:review \"findings\"]))'
  cj edn '(:steps %)' check.edn --table

cj run NAME ... -q EXPR, cj resume ID -q EXPR, cj doctor -q EXPR and
cj config -q EXPR apply EXPR the same way before printing.")

(def raw-keys
  "The keys cj run and cj resume leave out of every map in a recipe's result
  unless --raw: provider usage detail, settings sources, instruction files
  and native provider data."
  #{:usage :settings-sources :instructions :native})

(defn- without-raw-keys
  "m without the raw-keys it has. They are found by walking m's keys, not by
  lookup, so a sorted map whose keys do not compare with keywords is left
  alone."
  [m]
  (if-let [found (seq (filter raw-keys (keys m)))]
    (apply dissoc m found)
    m))

(defn trim
  "value with raw-keys removed from every map in it, at any depth. Each
  collection keeps its type and metadata, and a map its order: a map's values
  are replaced in it with assoc, since pouring them into an empty map, as
  clojure.walk does, makes an array-map of more than eight entries a hash map."
  [value]
  (cond
    (map? value) (let [m (without-raw-keys value)]
                   (reduce-kv (fn [acc k v] (assoc acc k (trim v))) m m))
    (vector? value) (with-meta (mapv trim value) (meta value))
    (set? value) (into (empty value) (map trim) value)
    (list? value) (with-meta (apply list (map trim value)) (meta value))
    (seq? value) (with-meta (doall (map trim value)) (meta value))
    :else value))

(defn- invalid! [message data & [cause]]
  (throw (ex-info message (assoc data :kind :invalid-input) cause)))

(defn- read-forms [text]
  (let [r (java.io.PushbackReader. (java.io.StringReader. text))]
    (loop [forms []]
      (let [form (read {:eof ::eof} r)]
        (if (= ::eof form) forms (recur (conj forms form)))))))

(defn compile-expr
  "A function of one argument that evaluates expr, the text of one or more
  forms, with the argument bound to % in cj.user (clajent.cli.api/user-ns!
  with dir as cwd) and returns the last form's value. An expr that is blank,
  does not read or does not compile is :invalid-input."
  [dir expr]
  (when (str/blank? expr)
    (invalid! "EXPR is empty; give a form such as (:status %)" {:expr expr}))
  (binding [*ns* (api/user-ns! dir)]
    (let [forms (try (read-forms expr)
                     (catch Exception e
                       (invalid! (str "EXPR " (pr-str expr) " does not read: " (ex-message e)) {:expr expr} e)))]
      (try (eval `(fn [~'%] ~@forms))
           (catch Exception e
             (invalid! (str "EXPR " (pr-str expr) " does not compile: " (ex-message e)) {:expr expr} e))))))

(defn- json-ready
  "value with keywords and symbols as strings (a keyword without its colon,
  namespace kept), and tagged literals and regexes as their printed text."
  [value]
  (walk/postwalk #(cond
                    (keyword? %) (subs (str %) 1)
                    (or (symbol? %) (char? %) (instance? java.util.regex.Pattern %)) (str %)
                    (tagged-literal? %) (pr-str %)
                    :else %)
                 value))

(defn- line [x] (if (string? x) x (pr-str x)))

(defn- cell [x]
  (str/replace (if (nil? x) "" (line x)) #"\s*\n\s*" " "))

(defn- label [k] (if (keyword? k) (subs (str k) 1) (line k)))

(defn table-text
  "rows, a map or a seq of maps, as aligned columns: a header of the keys in
  the order they first appear, then a line per map, columns two spaces apart.
  A string cell is printed as it is, nil as nothing, anything else as EDN."
  [rows]
  (let [rows (cond (map? rows) [rows]
                   (and (or (sequential? rows) (set? rows) (nil? rows)) (every? map? rows)) (vec rows)
                   :else (invalid! "--table takes a map or a seq of maps" {:value-type (str (type rows))}))
        cols (vec (distinct (mapcat keys rows)))
        lines (cons (mapv label cols) (for [r rows] (mapv #(cell (get r %)) cols)))
        widths (apply mapv (fn [& cs] (apply max (map count cs))) lines)
        pad (fn [w s] (str s (apply str (repeat (- w (count s)) \space))))]
    (if (empty? rows)
      ""
      (apply str (for [l lines] (str (str/trimr (str/join "  " (map pad widths l))) "\n"))))))

(defn text
  "value as cj prints it with format: nil, EDN as pprint writes it; :json, one
  line of JSON; :lines, each item of a collection (a map's entries) on its
  own line, a string as it is and anything else as EDN, nothing for nil, and
  any other value on one line; :table, table-text."
  [value format]
  (case format
    nil (with-out-str (pprint/pprint value))
    :json (str (json/write-str (json-ready value) :escape-slash false :escape-unicode false) "\n")
    :lines (apply str (map #(str (line %) "\n") (if (coll? value) value (when (some? value) [value]))))
    :table (table-text value)))

(defn apply-text
  "The text of (f value) in format (see text), with value itself when f is
  nil. An exception from f or from rendering its result is :invalid-input
  naming expr."
  [f expr value format]
  (try (text (if f (f value) value) format)
       (catch Exception e
         (if (= :invalid-input (:kind (ex-data e)))
           (throw e)
           (invalid! (str "EXPR " (pr-str expr) " failed: " (or (ex-message e) (str (class e))))
                     {:expr expr} e)))))

(defn query-args
  "[expr args] for argument strings: expr, the value after -q, or nil, and
  args without -q and its value. -q without a value or given twice is
  :invalid-input."
  [args]
  (loop [[a & more :as args] args expr nil kept []]
    (cond
      (empty? args) [expr kept]
      (= "-q" a) (cond
                   (nil? (first more)) (invalid! "-q needs an EXPR, such as '(:status %)'" {:argument "-q"})
                   expr (invalid! "-q given more than once" {:argument "-q"})
                   :else (recur (rest more) (first more) kept))
      :else (recur more expr (conj kept a)))))

(def ^:private formats {"--json" :json "--lines" :lines "--table" :table})

(defn parse-edn-args
  "{:expr :file :format} from cj edn's argument strings: EXPR, an optional
  FILE (- for stdin), and at most one of --json, --lines and --table."
  [args]
  (loop [[a & more :as args] args opts {} positional []]
    (if (empty? args)
      (let [[expr file & extra] positional]
        (when-not expr (invalid! "cj edn needs an EXPR" {:hint usage}))
        (when (seq extra)
          (invalid! (str "Unexpected argument " (pr-str (first extra))) {:argument (first extra) :hint usage}))
        (cond-> (assoc opts :expr expr)
          (and file (not= "-" file)) (assoc :file file)))
      (cond
        (formats a) (if (:format opts)
                      (invalid! "cj edn takes one of --json, --lines and --table" {:argument a})
                      (recur more (assoc opts :format (formats a)) positional))
        (str/starts-with? a "--") (invalid! (str "Unknown option " a) {:argument a :hint usage})
        :else (recur more opts (conj positional a))))))

(defn read-value
  "The first EDN value in text, from source (a file path or \"stdin\"), with
  unknown tags, such as #object, read as tagged literals. Text that is not
  EDN or holds no value is :invalid-input."
  [text source]
  (let [r (java.io.PushbackReader. (java.io.StringReader. (str text)))
        v (try (edn/read {:eof ::eof :default tagged-literal} r)
               (catch Exception e
                 (invalid! (str source " is not EDN: " (ex-message e)) {:source source} e)))]
    (when (= ::eof v)
      (invalid! (str source " holds no EDN value") {:source source}))
    v))

(defn edn-command
  "cj edn: the text to print for argument strings args, run from dir. stdin
  is a function returning the text of standard input."
  [dir args stdin]
  (let [{:keys [expr file format]} (parse-edn-args args)
        f (compile-expr dir expr)
        input (if file
                (let [given (java.io.File. ^String file)
                      path (if (.isAbsolute given) given (java.io.File. (str dir) ^String file))]
                  (when-not (.isFile path)
                    (invalid! (str "No file " (pr-str file)) {:argument file}))
                  (slurp path))
                (stdin))]
    (apply-text f expr (read-value input (or file "stdin")) format)))
