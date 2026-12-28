(ns is.simm.desktop.office-api
  (:require [is.simm.desktop.grid :as grid]
            [is.simm.desktop.legacy :as legacy]
            [is.simm.desktop.office :as office]
            [is.simm.desktop.package :as package]
            [is.simm.desktop.sheet :as sheet]))

(def functions
  "The same Vars supply sandbox functions and their signatures for linting."
  {'workbook #'sheet/workbook
   'analyze #'sheet/analyze
   'inspect #'office/inspect
   'macros #'legacy/macros
   'text #'legacy/text
   'runs #'package/runs
   'correct #'package/correct
   'xml #'package/xml
   'with-xml #'package/with-xml
   'grid #'grid/describe
   'edit #'grid/edit
   'create #'grid/create
   'simulate #'grid/simulate
   'with-simulation #'grid/with-simulation
   'replace-text #'office/replace-text})
