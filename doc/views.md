# Views: pages that a room builds for itself

This is an experiment. A view is one file in a Memory, `NAME.view.clj`, that becomes
a page of Simmis: a form, a dashboard, a list to work through, a calculation to
play with, or the controls of a [world](worlds.md). Ask an agent of the room,
for example “Build a page where we record who borrows which tool, and what is
overdue”. It proposes the file, you accept it and open it.

| At the top | Effect |
|---|---|
| **Page** and **Source** | What people use, and its text with a live preview beside it. The preview runs what you type before you save, and stores no records. If the text has a mistake, the last version that ran stays below the message. |
| **Page**, **Rules**, **3D scene** | Under Source: the files of the page. New rules take effect once they are saved. |
| **Ask for a change** | Puts a reference to the page in the composer of its room. Write what should be different and pick an agent. |
| **Save** or **Propose** | If you may only propose changes to the Memory, your text becomes a [proposal](proposals.md). |

A page is called what `(def title "Offers")` in it says, or like its file.

* **It says what to show, Simmis draws it.** Views are made of parts such as cards,
  fields, tables and charts, and have no styles of their own. So they fit in,
  in light and dark and on a phone.
* **Records are notes.** What a form saves is a Markdown note in a folder that the view
  names. People and agents can read, link, search and correct it without the view.
* **It acts as the person who uses it.** Someone who may only read the Memory
  cannot save with a view either. If somebody else has changed a note meanwhile, it is not overwritten.

[The guide](../runtime/resident/is/simm/desktop/views.md) that agents read has all parts.
[intake.view.clj](../examples/views/intake.view.clj) and
[ferry.view.clj](../examples/views/ferry.view.clj) are examples. Agents try a view with
the tool `simmis_view`: the server runs the same program, returns what it shows as
text, and can click and enter things without saving anything.

## What a view cannot do

The code runs in an interpreter, in a worker of a frame without an origin. It has
no network, session or page. It only describes, and the page decides:

| It wants to | The page allows |
|---|---|
| show something | known parts and tags, as text, without styles, addresses or HTML, up to 2 MB |
| read | the folders and worlds it names in `sources`, in its own Memory, as the viewer |
| save | only while a person uses it, only in those folders, 20 notes at a time |
| compute | two seconds for each answer, then it is stopped |

A view could still show wrong figures or save something else than its button says.
So review a view as you would a program.

## Limits today

* Notes are read again every ten seconds, not at once when somebody saves, and only
  the first 100 of a folder.
* A long calculation makes the page slow to answer. It should run on the server.
* On the server nothing limits the memory that a view uses while an agent tries it.
