(ns lab.dashboard-state
  (:require [clojure.java.io :as io]
            [lab.clajent-project :as live]
            [lab.project-lead :as lead]
            [lab.code-runtime :as code]))

(defonce runtime
  (lead/runtime {:state-file (or (System/getenv "CLAJENT_DASHBOARD_STATE")
                                 (.getAbsolutePath (io/file ".local/clajent-dashboard.edn")))}))
(def !state (:state runtime))

(defonce code-runtime
  (code/runtime {:repository live/source-root
                 :home (or (System/getenv "CLAJENT_CODE_WORK_HOME")
                           (str (io/file (.getParentFile (io/file live/source-root)) "clajent-code-work")))
                 :live-authorized? (= "1" (System/getenv "CLAJENT_CODE_WORK_LIVE"))}))
(def !code-state (:state code-runtime))
(defn code-command! [command] (code/command! code-runtime command))

(defn command! [command]
  (if (or (#{:wake-lead :configure-lead :pause-lead :add-lead-task :revise-lead-task} (:action command))
          (and (= :message (:action command)) (= lead/id (:scope command))))
    (lead/command! runtime command)
    (live/command! runtime command)))

(defonce shutdown-installed? (atom false))
(defn start! []
  ;; Only the server entrypoint starts the clock. Requiring/building is inert.
  (lead/put! runtime identity)
  (when (compare-and-set! shutdown-installed? false true)
    (.addShutdownHook (Runtime/getRuntime)
      (Thread. #(do (code/shutdown! code-runtime) (lead/shutdown! runtime))
               "dashboard-cleanup")))
  (lead/start-scheduler! runtime))
