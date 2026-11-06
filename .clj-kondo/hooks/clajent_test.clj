(ns hooks.clajent-test
  "clj-kondo macroexpand hooks for clajent's test macros. Each binds some of
  the names in its vector and evaluates the rest; these expand to a let that
  binds the names and evaluates the expressions, which is all the linter
  needs.")

(defn- bind [names exprs body]
  `(let [~@(mapcat (fn [n] [n (list (quote clojure.core/deref) (list (quote clojure.core/atom) nil))]) names)] [~@names ~@exprs] ~@body))

(defmacro with-fixture [[binding settings] & body] (bind [binding] [settings] body))
(defmacro with-peer [[conn cwd & exprs] & body] (bind [conn cwd] exprs body))
(defmacro with-queue [[handle cwd provider limit settings conn] & body]
  (bind (remove nil? [handle cwd conn]) [provider limit settings] body))
(defmacro with-session [[handle conn cwd provider settings opt-in] & body]
  (bind [handle conn cwd] [provider settings opt-in] body))
