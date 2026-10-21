# Independent JVM confirmation

The same saved probe confirmed the store-identity defect on JVM Clojure: exact
lookup preserved the published workflow, while query returned zero records.
Source stayed unchanged during this run. Its source hash differs from the BB
probe because the implementation attempt continued between observations; each
receipt and raw snapshot identifies the candidate actually observed.

See the [BB finding](../008b-root-probe/lessons.md) for the corrected contract.
