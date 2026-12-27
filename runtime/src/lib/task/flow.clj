(ns lib.task.flow
  "Macros for constructing task programs and joining nested steps.

   `flow` creates a cold task, while `flow!` constructs a root task and waits
   for it to end. Nested steps remain cold until joined by their parent."
  (:require [lib.task :as task]))


(defn flow-error-ex
  "Creates the structured exception thrown by a flow's `error!` helper."
  [type message]
  (ex-info message {:type type}))


(defmacro flow
  "Creates a cold task whose stored code executes `body`.

   Inside the body, these lexical helpers are available:

   - task*
   - progress!
   - error!

   Construction does not run `body`. Start a root task with `task/start!` or
   `task/join!!`; nested child tasks should be created with `<step!`, and
   existing external tasks should be joined with `<join!`."
  [name & body]
  `(task/->task
     ~name
     (fn [~'task*]
       (let [~'progress! (fn
                           ([progress#]
                            (task/progress! ~'task* progress#))
                           ([progress# message#]
                            (task/progress! ~'task* progress# message#)))

             ~'error!    (fn
                           ([type# message#]
                            (throw (flow-error-ex type# message#)))
                           ([error#]
                            (throw error#)))]

         ~@body))))


(defmacro flow!
  "Creates a root flow and waits for it to end with `task/join!!`.

   Returns the finished task: `@` reads its snapshot, `task/result!` its value."
  [name & body]
  `(doto (flow ~name ~@body)
     (task/join!!)))


(defn join-child!
  "What `<join!` expands to: joins `child` into `task` with `opts` and returns it. A child
   that failed fails the flow with its own exception: its error is the flow's error."
  [task child opts]
  (task/join!! task child opts)
  (task/result! child)
  child)


(defmacro <join!
  "Joins an existing child task into the current running flow.

   `target-progress` is the parent progress value the child should map to when
   it completes successfully. The child may be cold; `task/join!!` starts it
   when necessary. With `name`, the parent's reducers see the join under that
   name, and so does a failure. Returns the child task: `(:value @child)` is
   what it finished with. A child that failed fails the flow with the child's
   own exception.

   Must be used inside flow or flow!."
  ([target-progress child-expr]
   `(join-child! ~'task* ~child-expr {:progress-target ~target-progress}))

  ([target-progress name child-expr]
   `(join-child! ~'task* ~child-expr {:name ~name :progress-target ~target-progress})))


(defmacro <step!
  "Creates a cold child flow and joins it into the current running flow.

   `target-progress` is the parent progress value this step should reach when
   it completes successfully. `task/join!!` owns starting the child. Returns
   the child task after the blocking join completes.

   Must be used inside flow or flow!."
  [target-progress name & body]
  `(<join! ~target-progress (flow ~name ~@body)))


(comment "example"

  (flow! :install-ujima

    (sh! ..)
    (progress! 10 "disks ok")

    (<step! 40 :parition-disk
      
      (sh! ...)
      (progress! 20 "disk wiped")
      
      (sh! ..)
      (progress! 50 "MBR table created")

      (sh! ..)
      (progress! 90 "a/b patitions created")

      (when-not (:ok? (sh ..))
        (error! :error/patition-table "failed to verify pratition table")))


    (<join! 90 (pack/unpack! ..)) ;; external fn that retutns a task

    (when-not (validate! ...)
      (error! :error/bad-disk "install failed"))

    (progress! 100 "system valid")
    {:status ...}))
