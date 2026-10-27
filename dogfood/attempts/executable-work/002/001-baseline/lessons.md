Both runtimes reproduce three preflight admissions: CR-hidden depth, CR-hidden
metadata and 5000 recursive namespace-map prefixes. LF/CRLF depth rejects before
EDN read; valid LF/CR/CRLF comments retain meaning. Reader calls are intercepted
with a sentinel, so this demonstrates admission without causing reader overflow.
The baseline is red, not product verification. Initial fixture bytes were copied
after execution (unchanged by the caller), not pre-run bound; the next confirmation
pins them explicitly. Exact original fixture and failed command receipts remain.
