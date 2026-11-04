(ns clajent.tui.common
  "What the TUI's screens share: sending ops off the UI thread, flash
   messages, inputs, modals, the approval box and log lines."
  (:require
   [clajent.client :as a]
   [clajent.tui.style :as ui :refer [accent dim]]
   [charm.components.text-input :as ti]
   [charm.components.viewport :as vp]
   [charm.program :as program]
   [charm.style.border :as border]
   [charm.style.core :as style]
   [clojure.string :as str]))

(defn now [] (System/currentTimeMillis))

(defn flash [state text & [error?]]
  (assoc state :flash {:text text :error? error? :until (+ (now) (if error? 5000 2500))}))

(defn request-cmd [client op params]
  (program/cmd
   (fn []
     (try {:type :reply :op op :result (a/call client op params)}
          (catch clojure.lang.ExceptionInfo e {:type :reply :op op :error (ex-message e) :code (:code (ex-data e))})))))

(defn send-op [state op params] [state (request-cmd (:client state) op params)])

(defn expand-tabs
  "Tabs to spaces, at stops every n columns."
  [line n]
  (if-not (str/includes? line "\t")
    line
    (let [sb (StringBuilder.)]
      (doseq [ch line]
        (if (= ch \tab)
          (dotimes [_ (- n (mod (.length sb) n))] (.append sb \space))
          (.append sb ch)))
      (str sb))))

(defn clean
  "Text from an agent or a tool, safe to draw: escape sequences and control
   characters removed and tabs expanded. A tab or a stray escape moves the
   cursor without painting, so the previous frame shows through."
  [s]
  (when s
    (->> (str/split (-> (str s)
                        (str/replace #"\u001b\[[0-9;?]*[ -/]*[@-~]" "")
                        (str/replace #"\u001b\][^\u0007\u001b]*(\u0007|\u001b\\)" "")
                        (str/replace #"\r\n" "\n")
                        (str/replace #"[\u0000-\u0008\u000b-\u001f\u007f]" ""))
                    #"\n" -1)
         (map #(expand-tabs % 4))
         (str/join "\n"))))

(defn input [placeholder]
  (ti/text-input :prompt "› " :placeholder placeholder :width 54
                 :prompt-style (style/style :fg accent :bold true)))

(defn modal [title body]
  (style/render (style/style :border border/rounded :border-fg accent :padding [1 2] :width 64)
                (str (style/styled title :fg accent :bold true) "\n\n" body)))

(defn choices
  "Options in a row, the current one bracketed."
  [options current]
  (str/join "  " (for [o options]
                   (if (= o current)
                     (style/styled (str "[" (name o) "]") :fg accent :bold true)
                     (style/render dim (name o))))))

(defn pending-box
  "Requests waiting for an answer, in a yellow box, or nil when there are none."
  [pending w]
  (when (seq pending)
    (style/render (style/style :border border/rounded :border-fg ui/yellow :padding [0 1] :width (- w 4))
                  (str/join "\n" (concat [(style/styled (str (count pending) " waiting for approval") :fg ui/yellow :bold true)]
                                         (for [{:keys [tool detail]} pending]
                                           (ui/trunc (clean (str tool "  " detail)) (- w 8)))
                                         [(style/render dim "a allow first · d deny first")])))))

(defn box-height [pending] (if (seq pending) (+ 4 (count pending)) 0))

(defn log-view
  "A session's log, newest at the bottom, in h lines."
  [log w h]
  (let [lines (for [{:keys [ts text]} log]
                (str (style/render dim (format "%tT" (java.util.Date. (long ts)))) "  " (clean text)))]
    (-> (vp/viewport (str/join "\n" lines) :width (- w 2) :height (max 3 h))
        vp/scroll-to-bottom vp/viewport-view)))
