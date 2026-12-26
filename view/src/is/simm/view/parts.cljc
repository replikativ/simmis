(ns is.simm.view.parts
  "What a view can be made of. Its own namespace, because the page needs it
   without the interpreter.")

(def tags '#{div span p h2 h3 h4 ul ol li strong em small code pre table thead tbody tr th td})

(def parts
  "What a view is made of besides `tags`, with what each part understands."
  '{row #{} column #{} card #{:title} note #{:kind}
    figures #{:items}
    stepper #{:label :value :unit :min :max :step :help :on-change}
    slider #{:label :value :unit :min :max :step :help :on-change}
    choice #{:label :value :options :help :on-change}
    field #{:label :value :type :help :placeholder :on-change}
    button #{:kind :disabled :on-click}
    records #{:columns :rows :empty :on-open}
    chart #{:kind :title :unit :x :series}
    scene #{:file} timeline #{:numbers}})
