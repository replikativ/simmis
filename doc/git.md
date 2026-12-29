# Work on a Memory with Git

Every Memory is also a Git repository. Clone it, commit as usual and push a
branch: the branch becomes a proposal that others review in Simmis.

## Set up

1. Create an access token in **Personal settings**. It is shown once. Git asks
   for a user name, which can be anything, and for a password, which is the
   token. A credential helper can remember it.
2. Copy the address of the Memory from its settings and clone it.

```bash
git clone https://simmis.example/git/handbook-3454dc9e.git
```

You can clone what you can read in Simmis, and push where you may propose
changes. The end of the address identifies the Memory, so it still works after
the Memory gets another title.

## Propose a change

```bash
git switch -c opening-hours
# edit and commit
git push -u origin opening-hours
```

Git prints a link to the new proposal. It takes its title from the commit if
there is only one, and from the branch otherwise. To choose them yourself:

```bash
git push origin opening-hours -o title="New opening hours" -o description="From May"
```

* Push again to add a version. Earlier versions stay readable, also after a
  force push. A decision applies to the version that the reviewer has seen.
* Delete the branch to withdraw the proposal.
* `main` takes no pushes. It changes when someone with write access accepts a
  proposal, or edits the Memory in Simmis.
* Everyone who can read the Memory sees its branches. Only the author of a
  branch or a reviewer may replace or delete it.

You can also begin from a branch that somebody else pushed. Your push to it is
the next version of their proposal.

The room that the Memory came with gets a thread for each proposal.

## Accept

**Accept** merges the branch into `main` with a merge commit. Your commits keep
their hashes, so `git branch --merged` knows the branch afterwards. If `main`
has moved, Simmis merges the two. If both changed the same lines, it says where.
Resolve that on your computer and push again:

```bash
git fetch && git merge origin/main
```

## Continue what an agent made

Agents commit their changes to branches too, and so do [drafts](proposals.md#drafts) in
Simmis. These branches are in a second repository of the Memory, which only its
reviewers can read. Its address ends in `-review.git`. The page of a proposal
shows the commands:

```bash
git fetch https://simmis.example/git/handbook-3454dc9e-review.git mira/opening-hours
git switch -c opening-hours FETCH_HEAD
# fix and commit
git push https://simmis.example/git/handbook-3454dc9e-review.git HEAD:mira/opening-hours
```

The push is the next version of the same proposal, with the same discussion.
Commits of an agent name the agent, with an address like
`<id>@agents.simmis.invalid`. The proposal also says who asked for it.

## Import a repository

For a private GitHub project, first add a connection in **Personal settings →
GitHub connections**. Give it a name and use a
[fine-grained personal access token](https://docs.github.com/en/authentication/keeping-your-account-and-data-secure/managing-your-personal-access-tokens)
with **Contents** set to **Read-only** for just the repositories you need.
Saving it does not contact GitHub. If the section is missing, the operator can
[enable personal connections](memory.md#personal-github-connections).

Create an empty Memory with **+ Add memory**.
Open **Memory settings → Import from GitHub** and paste the repository URL.
Choose your connection under **GitHub access** for a private project. Public
access is the default and never uses a saved token.
Leave the branch blank for the default, or enter a name such as `release/2.x`.
Choose what happens after import.

* **Import once** (the default) copies the history without saving a connection.
* **Keep connected** saves the branch you approve for later, read-only pulls.
  It stays on that branch even if GitHub's default changes.

Choose **Preview import**. Check the branch, commit and changed files. If the project includes
`simmis-checks.edn`, review the checks it will require for future proposals.
Choose **Import Git history** or **Import and keep connected** to adopt the
branch as `main` in the Memory.
This includes earlier commits and deleted files. You can also discard the
preview without changing the Memory.

Check who belongs to the room and which providers its agents use before
sharing the history. In **Room settings → Attach Memory**, choose the imported
Memory and give the room **Propose** access. An agent can now propose changes.
Once accepted, they appear on `main` in the Memory. GitHub stays unchanged.

For a connected project, choose **Preview pull** in **Memory settings** to
check for updates. Review the changes and choose **Apply pull** or **Discard
preview**. Local edits are merged with the incoming branch. A conflict or a
rewrite that removes the last imported commit stops the pull. **Disconnect**
stops tracking the branch and keeps all files and history. A new connection
requires an empty Memory.

For push access or a server-managed connection, ask the operator to
[configure a remote](memory.md#git-synchronization). For larger projects or
a repository on your computer, you can also import from a local clone.
Create a Memory, push the branch you want and accept the proposal. If the
histories have no commit in common, accepting the proposal keeps both histories
and their files unless a path has different contents in each project.

```bash
git push https://simmis.example/git/tools-1f0c2a9e.git main:import
```

The first import takes a moment: about half a minute for a project with 1,700
files and 440 commits. Later pushes to it take a second or two.

## Large files with Git LFS

Use the shared Git address of a Memory. With Git LFS installed, start on a
branch in your clone. For example, to propose a video, run

```bash
git lfs install --local
git switch -c demo
git lfs track '*.mp4'
git add .gitattributes demo.mp4
git commit -m "Add the demo"
git push -u origin demo
```

**Use this only for files you want to share with every reader of the
Memory.** Anyone who can propose may upload. A reader who knows a file's
object ID can download it as soon as it is uploaded, even if the push
fails or the proposal is rejected. Reviewers can download these same
files through `-review.git`. That address refuses LFS uploads. A private
branch keeps the proposed changes private. It gives no extra privacy to
the shared files they reference. A Memory with hidden files refuses Git
LFS transfers until they are shown again or erased.

Git stores a small pointer in the commit. The usual 16 MiB limit applies
to the pointer. Each separate Git LFS upload may be up to 2 GiB, independent
of the incoming pack limit. Git LFS files
stay beside the Memory, including files whose pointers were removed. To
get history first and then only the files you need, use
`GIT_LFS_SKIP_SMUDGE=1 git clone <address>` and, in the clone,
`git lfs pull --include='demo.mp4'`.

Simmis uses the same [large file store](memory.md#large-files) for Git
and browser uploads. A clone without Git LFS gets the pointers. Install
Git LFS and run `git lfs pull` to get the files later.
The server does not fetch these files from other remotes during Git import
or synchronization, or check their availability on acceptance. Keep a
copy of the files and use the Git LFS client to transfer them. File
locking is unavailable.

### Reading a sample in an agent Run

In `clojure_eval`, use the Memory ID, published revision and relative
path to read just the bytes you need. For example, with `id` bound to
the Memory ID, copy the first 4 KiB into scratch.

```clojure
(require '[simmis.memory :as mem] '[babashka.fs :as fs])
(let [rev (:revision (mem/open id))
      data (mem/large-bytes id rev "data/arrivals.bin" 0 4096)]
  (fs/write-bytes "/scratch/sample.bin" data)
  (count data))
```

The offset starts at zero and the range must fit inside the file. Omit
both numbers to read the whole file. Each read is limited to 128 MiB
and the usual workspace limits apply to saved copies. The pointer in
the Memory stays unchanged.

## What a Memory takes

A Memory holds any kind of file, code included. These cannot be accepted, and
the proposal says why:

* symbolic links and submodules
* changes to `Collections/` and the removal of a record, which are done in
  Simmis
* a `Schema/managed.edn` that changes or removes a type or property. It can only
  add some
* a record or a page with a type that does not fit its type, and a record
  (`Entities/`) that both sides changed
* removing a page that a record still refers to
* files in the history larger than 16 MiB, or more than 5,000 changed files

The default limit is **512 MiB per incoming pack**. A Memory can grow larger.
You can push successive commits to the same proposal. Acceptance has no
aggregate pack byte limit. When a large file created in the Memory already
has chunks in the same store, branches can share those chunks. Other missing
objects are streamed. Acceptance still checks the reviewed tip, at most
200,000 missing objects, the changed files and the project's required checks.
When an agent resumes a proposal, it copies the changed files into its
private workspace in batches of up to 16 MiB. Text
indexing still holds the changed text for one merge in memory. If you require a [machine check](code.md), its
checkout still has a separate 64 MiB limit. See also [staging batches from
Drive](workspace-import.md).

The operator can change the incoming pack limit for Git pushes and remote
pulls with `SIMMIS_GIT_PACK_MIB` (a positive whole number of MiB). Set it
before startup. Uploads are staged beside the Memory stores. Allow space for
four simultaneous uploads, their stored objects and any remote import. A fifth
upload gets HTTP 503 and can be retried. Large files, indexing, object
metadata and checks still need memory. A pack limit alone cannot bound those
costs. [Configured outbound sync](memory.md#git-synchronization) has a separate limit.

Tags are refused, and there is no SSH. A repository with symbolic links, records or files over the limit cannot
become a Memory as it is.

## People and access

Commits made in Simmis carry the name of the person and an address like
`<id>@people.simmis.invalid`. Real email addresses are never published. Commits
you push keep the name and address that you configured in Git, for everyone who
can clone the Memory.

A token acts as you. It stops working when you revoke it, when it expires, or
when your account is suspended. Losing access to a Memory also ends access
through Git at once, but not to copies that were cloned before.

Behind a proxy, `SIMMIS_URL` decides the address that Git prints. The proxy has
to pass on `/git/`, allow the incoming pack limit plus 1 MiB for request
framing (513 MiB by default) and keep the `Authorization` header out of its logs.
[Large files](memory.md#large-files) come through `/git/` with Git LFS and through
`/upload/` from the browser. For them it has to allow 2 GiB, and pass on what it
gets at once instead of storing it first. In nginx, that is

```nginx
location ~ ^/(git|upload)/ {
    client_max_body_size 2g;
    proxy_request_buffering off;
    proxy_read_timeout 600s;
    # and proxy_pass with the headers, as for the rest
}
```

The proxy of `deploy/https.yaml` needs no setting.
