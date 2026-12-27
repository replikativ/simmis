# Working on Simmis

Read the [specification](doc/spec.md) first. It says what Simmis is for, what always holds, and the one
mechanism for each concern.

* Before you build something, find its row under
  [One mechanism for each concern](doc/spec.md#one-mechanism-for-each-concern) and extend that mechanism.
  Build nothing on what is listed there to go.
* If your change breaks a rule, closes a gap or builds something planned, change the specification in
  the same pull request, and name the rule in its description. If a rule is in the way, say so and
  ask. Don't work around it.
* Delete what you replace, with its tests and docs. Simmis is alpha: write no migrations and no
  code for old data.
* On screen and in the guides, use the [words](doc/spec.md#words) of the specification.
* What Spindel, Dvergr, Foerster, Geschichte or Datahike should do is changed there and released, not worked
  around here.

[CONTRIBUTING.md](CONTRIBUTING.md) says how to build and test, and where to make a change.
Work in one [running REPL](doc/desktop.md#develop-with-a-warm-repl-and-shadow), run the tests that you
touched there, and leave whole suites to one run before the pull request.
