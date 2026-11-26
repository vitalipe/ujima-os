(ns ujima.desktop.http
  "The desktop module — mounted at ujima-desktop on the loopback listener, one base
   per concern: pushed projections, verbs, the widget-shaped reads and gestures that
   are not domain state, the catalog, and files. The verbs mirror /api's for this
   machine only — no :scope, because this tier IS the session."
  (:require [lib.http.routes             :as routes]
            [schema.ujima.shares         :as shares]
            [ujima.circle.self           :as self]
            [ujima.control.commands      :as effects]
            [ujima.desktop.app           :as app]
            [ujima.desktop.http.streams  :as streams]
            [ujima.desktop.places        :as places]
            [ujima.control               :as control]
            [ujima.control.queries       :as queries]
            [ujima.desktop.http.files    :as files]))


;; --- the verbs -----------------------------------------------------------

;; public: tools.shell.sim answers the app verbs from a fake world over this same table
(def verbs
  ;; no hold verbs here: the hold is the circle's, taken and handed back over the signed tier.
  ;; A machine that could release itself is not held, and the token stick's escape needs no
  ;; route — it calls app/release! in-process.
  {"app/open"     {:doc     "Open an app by catalog id."
                   :params  [:map [:app [:string {:min 1}]]]
                   :handler (fn [{:keys [app]}] (app/run! (keyword app)))}

   "app/close"    {:doc     "Close the focused app."
                   :handler (fn [_] (app/close-focused!))}

   "app/home"     {:doc     "Go to the home workspace."
                   :handler (fn [_] (app/go-home!))}

   "app/open-url" {:doc     "Open a URL in the Web app."
                   :params  [:map [:url [:string {:min 1}]]]
                   :handler (fn [{:keys [url]}] (app/open-url! url))}

   "app/open-file" {:doc     "Open a file in a catalog app, by id (the image's mimeapps decides which)."
                    :params  [:map [:app [:string {:min 1}]] [:path [:string {:min 1}]]]
                    :handler (fn [{:keys [app path]}] (app/open-file! (keyword app) path))}

   "app/next"     {:doc     "Focus the next open app."
                   :handler (fn [_] (app/cycle! 1))}

   "app/prev"     {:doc     "Focus the previous open app."
                   :handler (fn [_] (app/cycle! -1))}

   "keyboard/layout" {:doc     "Set the layout; only codes in available-layouts are accepted."
                      :params  [:map [:layout [:string {:min 1}]]]
                      :handler (fn [{:keys [layout]}] (effects/change-keyboard-layout! layout :session))}

   ;; a named verb, not settings/**: the generic write stays on the signed tier
   "audio/muted"  {:doc     "Mute or unmute this machine."
                   :params  [:map [:value :boolean]]
                   :handler (fn [{:keys [value]}] (effects/change-setting! [:audio :muted] value :session))}

   "audio/volume" {:doc     "Set the active output's volume; the effect clamps to 0-100."
                   :params  [:map [:value [:or :int :double]]]
                   :handler (fn [{:keys [value]}] (effects/change-current-volume! value :session))}

   ;; the session's shares; whether :path is a folder is the app's business
   "shares/add"    {:doc     "Share a folder inside a place, :ro by default, under :name (the folder's by default); the same folder again changes its access or name."
                    :params  [:map [:place shares/place-id] [:path [:string {:min 1}]]
                                   [:access {:optional true} [:enum :ro :rw]]
                                   [:name   {:optional true} shares/share-name]]
                    :reply   true
                    :handler (fn [share] (self/share! share))}

   "shares/remove" {:doc     "Unshare a folder."
                    :params  [:map [:place shares/place-id] [:path [:string {:min 1}]]]
                    :handler (fn [share] (self/unshare! share))}

   ;; the mount runs after the reply; the stream says :ready or :invalid
   "places/mount"  {:doc     "Mount the share behind a peer place, by its id; the outcome arrives on the places stream."
                    :params  [:map [:place [:tuple [:enum :peer] [:string {:min 1}]]]]
                    :handler (fn [{:keys [place]}] (places/mount! place))}})


;; --- what this module serves ---------------------------------------------

(defn endpoints [{:keys [static-root]}]
  ;; every error a verb here can raise — an unnamed one is a 500
  {:errors {:app/unknown-app         404
            :app/bad-url             400
            :keyboard/unknown-layout 409
            :audio/no-output         409
            :shares/name-taken       409
            :shares/unknown-share    404
            :places/unknown-place    404}

   :routes
   (merge
     (routes/commands {:base "commands" :commands verbs})

     ;; the authoritative projections, pushed
     {"GET  /stream/state"  (fn [req] (streams/stream-ui   req))
      "GET  /stream/apps"   (fn [req] (streams/stream-apps req))
      "GET  /stream/places" (fn [req] (streams/stream-places req))

      ;; a read the stream doesn't carry, for a keybind
      "GET  /ui/keyboard/layout/next"  (fn [_] {:status 200
                                                :body   {:next (queries/next-keyboard-layout (control/settings))}})

      "GET  /app/catalog"  (fn [_] {:status 200 :body {:apps (app/catalog-listing)}})

      "GET  /assets/app-icon/*"      (fn [{[id]   :path-params}] (files/icon-file id))
      "GET  /assets/app-preview/*/*" (fn [{[id n] :path-params}] (files/preview-file id n))
      "GET  /assets/wall.png"        (fn [_] (files/wall static-root "wall.png"))})})
