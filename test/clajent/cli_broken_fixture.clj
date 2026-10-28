(ns clajent.cli-broken-fixture
  "Fails to load on purpose: cj doc must report a load error, not not-found."
  (:require [clajent.no-such-dependency]))
