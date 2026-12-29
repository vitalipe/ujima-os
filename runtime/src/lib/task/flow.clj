(ns lib.task.flow
  "Macros for constructing task programs and joining nested steps.

   `flow` creates a cold task. Nested steps remain cold until their parent starts
   and joins them."
  (:require [lib.task :as task]))


(defn flow-error-ex
  "What a flow's `error!` helper throws: `label` becomes the task's `:error`."
  [label message]
  (ex-info message {:error label}))


(defmacro flow
  "Creates a cold task whose stored code executes `body`.

   Inside the body, these lexical helpers are available:

   - task*
   - progress!
   - error!

   Construction does not run `body`. Start a root task with `task/start!` or
   `task/start!!`; nested child tasks should be created with `<step!`, and
   cold tasks made elsewhere should be joined with `<join!`."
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
                           ([label# message#]
                            (throw (flow-error-ex label# message#)))
                           ([error#]
                            (throw error#)))]

         ~@body))))


(defn join-child!
  "What `<join!` expands to: starts cold `child` with `start-opts`, joins it into `task`
   over the span from where `task` stands to `target` and returns it. A child that
   failed fails the flow: its error is the flow's error."
  [task child start-opts target]
  (let [from (get-in @task [:progress :progress])]
    (task/join!! task (task/start! child start-opts) {:progress-span [from target]}))
  (task/result! child)
  child)


(defmacro <join!
  "Starts a cold child task and joins it into the current running flow.

   `target-progress` is the parent progress value the child should map to when
   it completes successfully. With `name`, the child is started under that
   name. Returns the child task: `(task/result! child)` is what it finished with. A
   child that failed fails the flow with the child's error.

   A task that is already running is joined with `task/join!!`.

   Must be used inside flow."
  ([target-progress child-expr]
   `(join-child! ~'task* ~child-expr nil ~target-progress))

  ([target-progress name child-expr]
   `(join-child! ~'task* ~child-expr {:name ~name} ~target-progress)))


(defmacro <step!
  "Creates a cold child flow and joins it into the current running flow.

   `target-progress` is the parent progress value this step should reach when
   it completes successfully. A string before the body is the step's title: it
   is shown from the start, until the step reports progress of its own.

     (<step! 97 :verify \"fsck + grow the root fs\"
       (sudo$! e2fsck ...))

   Returns the child task after the blocking join completes.

   Must be used inside flow."
  [target-progress name & body]
  (let [title (when (and (string? (first body)) (next body)) (first body))
        body  (if title (rest body) body)]
    `(join-child! ~'task*
                  (flow ~name ~@body)
                  ~(when title {:title title})
                  ~target-progress)))


(comment "example"

  (flow :install-ujima

    (sh! ..)
    (progress! 10 "disks ok")

    (<step! 40 :parition-disk "partitioning the disk"

      (sh! ...)
      (progress! 20 "disk wiped")
      
      (sh! ..)
      (progress! 50 "MBR table created")

      (sh! ..)
      (progress! 90 "a/b patitions created")

      (when-not (:ok? (sh ..))
        (error! :disk/partition-table "failed to verify pratition table")))


    (<join! 90 (pack/unpack! ..)) ;; external fn that retutns a task

    (when-not (validate! ...)
      (error! :disk/bad "install failed"))

    (progress! 100 "system valid")
    {:status ...}))
