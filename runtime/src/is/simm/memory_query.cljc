(ns is.simm.memory-query
  "Datahike % input for a published Memory. Use entity IDs within one
   snapshot and its :fields map for named properties. Resolve ordinary
   wiki paths and aliases in the wiki reader.")

(def rules
  '[[(file-page ?file ?page)
     [?file :finder/path ?path] [?page :kg/page ?path]]
    [(record-page ?row ?page)
     [?row :simmis.row/id ?id] [?page :kg/id ?id] [?page :kg/page _]]
    [(property ?row ?fields ?key ?value)
     [(get ?fields ?key) ?attr] [?row ?attr ?value]]
    [(claim-evidence ?claim ?fields ?source ?locator ?revision)
     (property ?claim ?fields :claim/sources ?source)
     (property ?source ?fields :evidence/locator ?locator)
     (property ?source ?fields :evidence/revision ?revision)]
    [(page-block ?page ?block)
     [?page :kg/page ?path] [?block :kg/file ?path] [?block :kg/parent _]]
    [(outline-child ?parent ?child)
     [?parent :kg/id ?id] [?child :kg/parent ?id]]
    [(block-annotation ?block ?annotation)
     [?block :kg/id ?id] [?annotation :annotation/block ?id]]
    [(link-source ?link ?node)
     [?link :kg/source ?id] [?node :kg/id ?id]]
    [(bound-target ?link ?block)
     [?link :kg/destination ?id] [?block :kg/id ?id] [?block :kg/kind :group]]
    ;; Functions, sections, cells: names as others use them, "app.model.Task.run".
    [(defined ?name ?path ?form)
     [?form :code.form/defines ?name] [?file :code.file/forms ?form] [?file :code.file/path ?path]]
    [(used ?name ?path ?form)
     [?form :code.form/uses ?name] [?file :code.file/forms ?form] [?file :code.file/path ?path]]
    [(changed ?name ?commit)
     [?form :code.form/defines ?name] [?change :code.change/added ?form] [?change :code.change/commit ?commit]]
    [(changed ?name ?commit)
     [?form :code.form/defines ?name] [?change :code.change/removed ?form] [?change :code.change/commit ?commit]]])
