(ns is.simm.desktop.mirror-draft
  "An explicit, independent copy into a private file Memory. Publishing
   from that Memory reviews a single file on its accepted head."
  (:require [is.simm.desktop.files :as files]
            [is.simm.desktop.hidden :as hidden]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.trusted-review :as review]
            [is.simm.desktop.git-server :as git]
            [is.simm.desktop.large :as large]))

(defn- check [ok]
  (when-not ok (throw (ex-info "Private file unavailable" {}))))

(defn basis [{:keys [file-conn organization]} actor memory path]
  (files/binary-path! path)
  (check (and (string? memory) (= memory (str (parse-uuid memory)))))
  (let [dest (org/private-file-destination @organization (parse-uuid actor) (parse-uuid memory))]
    (check dest)
    (let [conn (file-conn memory)]
      (check (not (hidden/some? conn)))
      {:memory memory :path path :destination dest :basis (files/head conn)})))

(defn read-main [{:keys [file-conn]} {:keys [memory path basis]}]
  (let [conn (file-conn memory)
        bytes (hidden/read-at (atom @conn) (parse-uuid basis) path)]
    (check (and (bytes? bytes) (<= (alength ^bytes bytes) files/max-bytes) (not (large/pointer bytes))))
    bytes))

(defn copy! [host actor {:keys [target label selection id]} current? preview! {:keys [memory path confirm head]}]
  (let [source (select-keys target [:provider :address])
        target (basis host actor memory path)
        {:keys [original name size]} (preview!)
        _ (check original)
        valid! #(check (and (current?) (= target (basis host actor memory path))))
        decision (review/personal! host actor confirm
                   #(do (valid!)
                        {:display (assoc source :action "mirror-draft-v1"
                                   :label label :selection selection :mirror id
                                   :origin (:path original)
                                   :file (:id original) :version (:version original) :size size
                                   :destination (get-in target [:destination :title])
                                   :memory memory :path path :basis (:basis target))}) identity)]
    (if (:error decision)
      decision
      (let [verified (preview!)
            bytes (:provider (meta verified))
            _ (check (and (= original (:original verified)) (= head (:head verified))
                          (not (large/pointer bytes))))
            value (or (when-not (files/binary? path) (files/decode bytes)) (files/binary-bytes path bytes))
            command {:command (str (random-uuid)) :memory memory :basis (:basis target)}
            title (str "Copy " name " from private mirror")]
        (git/change! host actor command valid!
          (fn [child]
            {:title title
             :reply (files/publish-batch! child actor command (constantly [{path value}]) :message title)}))))))
