(ns clajent.tui.style
  "Shared look and small layout helpers for the TUI apps."
  (:require
   [charm.components.table :as table]
   [charm.style.border :as border]
   [charm.style.core :as style]))

(def dim (style/style :fg 244))
(def bold (style/style :bold true))
(def accent (style/hex "#c792ea"))
(def green (style/hex "#a6e3a1"))
(def yellow (style/hex "#f9e2af"))
(def red (style/hex "#f38ba8"))

(def source-color {:claude (style/hex "#fab387") :codex (style/hex "#94e2d5")})

(defn cycle-in [xs x] (get xs (mod (inc (.indexOf ^java.util.List xs x)) (count xs))))

(defn fmt-ago [ms]
  (let [s (quot (max 0 ms) 1000)]
    (cond
      (< s 60) (str s "s")
      (< s 3600) (str (quot s 60) "m")
      (< s 86400) (str (quot s 3600) "h" (quot (rem s 3600) 60) "m")
      :else (str (quot s 86400) "d"))))

(defn table-nav
  "table/table-update for a navigation key, safe on any table. charm's table
   moves :offset to 1 on down, j, end or G when it has no rows, and
   table-view then fails taking rows from past the end, so an empty table
   ignores the key and a moved one keeps its offset within its rows."
  [tbl m]
  (if (empty? (:rows tbl))
    [tbl nil]
    (let [[t cmd] (table/table-update tbl m)]
      [(update t :offset #(-> (or % 0) (min (dec (count (:rows t)))) (max 0))) cmd])))

(defn keep-cursor-visible
  "table-set-rows resets :offset to 0 and table-set-cursor does not scroll,
   so restore the previous offset and nudge it until the cursor is on screen."
  [tbl offset]
  (let [h (:height tbl)
        c (or (table/table-cursor tbl) 0)
        offset (cond (zero? h) 0
                     (< c offset) c
                     (>= c (+ offset h)) (inc (- c h))
                     :else offset)]
    (assoc tbl :offset (max 0 offset))))

(defn panel [width height title body]
  (style/render (style/style :border border/rounded :border-fg 240
                             :width width :height height :padding [0 1])
                (str (style/render bold title) "\n" body)))

(defn kv [k v] (str (style/render dim (format "%-8s" k)) v))

(defn trunc [s n] (let [s (str s)] (if (> (count s) n) (str (subs s 0 (max 0 (dec n))) "…") s)))
