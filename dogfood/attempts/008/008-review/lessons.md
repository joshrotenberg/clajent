# Independent review requested five bounded repairs

Claude's tools-disabled review returned changes-requested, two medium/three low
findings, with no executed checks. Caller accepted all five: exact ID lookup must
include observed children regardless of listing visibility; unsupported explicit
file roots cannot look empty; same-provider overlapping roots duplicate sources;
Unicode lowercasing indices need original-source mapping; and parent lineage must
not silently change. No provider verdict was treated as acceptance/integration.

009 reproduced nine failures/zero errors over22tests/109assertions per runtime.
A load-only follow-up test draft had extra closing parentheses before009; its
exact draft is retained under008/raw. A source bracket typo was corrected before
010. These are caller editing/preflight errors, separate from actual regressions.
The metadata-only observer helper also had a discarded unmatched-delimiter typo; it
read no events and changed no files. Review's original manifest/raw events/prompt,
JSON result, config and builder remain retained.
