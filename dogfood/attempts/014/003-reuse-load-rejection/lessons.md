# Rejected bootstrap workflow load

A broad source replacement matched both config and bad-config, duplicating the
skill/lesson binding block inside a fixture. BB rejected the unbound bad-config
before the workflow entrypoint ran; no history store or provider was launched.
Rejected exact source and raw compiler diagnostic retained. Caller removes the
duplicated fixture block in the new workflow; the original saved workflow remains
unchanged. Future edits target a unique full binding, then load-check before use.
