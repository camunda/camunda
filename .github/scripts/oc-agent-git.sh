#!/usr/bin/env bash
# The git commands an OC fix agent may run to record its changes, which have to
# write the workspace and so run as the runner user, not the sandbox user.
# Installed root-owned as /usr/libexec/oc-agent/agent-git by oc-agent-sandbox-setup.sh.
#
# Usage: agent-git branch|switch|add|commit [<args>...]
#        agent-git --verify   (used by the job: only checks the config)
#
# Git runs code named in its configuration (filters, hooks, fsmonitor, diff
# drivers, transports). The agent is denied edits under .git/, and this wrapper
# also refuses to run when .git/config differs from the copy taken before the
# agent started (/etc/oc-agent/git-config.sha256). It ignores the global and
# system config and the caller's environment, turns hooks off and blocks every
# transport, so .gitattributes or .gitmodules in the workspace reach nothing.
# There is no `restore`: its --source takes any tree, so a subtree committed
# under tests/ could be restored over the suite-root .prettierrc.
set -uo pipefail

# Claude Code's user cannot write .git, so it hands the call to the runner user.
if [ "$(id -un)" = oc-claude ]; then
  exec sudo -n -u "$(cat /etc/oc-agent/runner)" -- /usr/libexec/oc-agent/agent-git "$@"
fi

repo=$(cat /etc/oc-agent/repo 2>/dev/null) || { echo "agent-git: no workspace is set up" >&2; exit 2; }
if [ ! -f /etc/oc-agent/git-config.sha256 ] \
   || ! sha256sum --quiet --check /etc/oc-agent/git-config.sha256 >/dev/null 2>&1; then
  echo "agent-git: ${repo}/.git/config changed since the agent started; refusing to run git" >&2
  exit 1
fi
if [ -e "${repo}/.git/config.worktree" ]; then
  echo "agent-git: ${repo}/.git/config.worktree exists; refusing to run git" >&2
  exit 1
fi

sub="${1:-}"
case "$sub" in
  --verify) exit 0 ;;
  branch|switch|add|commit) ;;
  *)
    echo "usage: agent-git branch|switch|add|commit [<args>...]" >&2
    exit 2
    ;;
esac
shift

# Each subcommand takes only the options the manual uses. Any other option is
# refused, since some read a file as the runner user and put it where the
# agent can read it (commit --file/--template, --pathspec-from-file) or run a
# program (commit --gpg-sign). A value that starts with "-" goes after "--".
refuse_arg() { echo "agent-git: ${sub} does not accept ${1}" >&2; exit 2; }
args=("$@")
for ((i = 0; i < ${#args[@]}; i++)); do
  a="${args[$i]}"
  [ "$a" = "--" ] && break
  [[ "$a" == -* ]] || continue
  case "$sub:$a" in
    branch:--show-current|branch:--list|branch:-a|branch:-v) ;;
    switch:-c|switch:-C|switch:--create|switch:--detach|switch:--discard-changes) ;;
    add:-A|add:--all|add:-u|add:--update|add:-N|add:--intent-to-add) ;;
    commit:-a|commit:--all|commit:--amend|commit:--no-edit|commit:--allow-empty) ;;
    commit:-m|commit:-am|commit:--message)
      i=$((i + 1))
      [ "$i" -lt "${#args[@]}" ] || refuse_arg "${a} without a message"
      ;;
    commit:--message=*) ;;
    *) refuse_arg "$a" ;;
  esac
done

# The job takes this lock before it reads the workspace, so a git call still
# running after Claude Code ends is waited for: git inherits the descriptor.
if ! { exec 9>>/run/oc-agent/git.lock && flock 9; }; then
  echo "agent-git: cannot take the git lock" >&2
  exit 1
fi
if [ -e /run/oc-agent/git.closed ]; then
  echo "agent-git: the job has read the workspace; refusing to run git" >&2
  exit 1
fi
cd "$repo" || exit 1
safe_git() {
  # A pager would run as the runner, and less can start a shell.
  env -i HOME=/nonexistent PATH=/usr/bin:/bin LANG=C.UTF-8 GIT_PAGER=cat PAGER=cat \
    GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_EDITOR=true GIT_TERMINAL_PROMPT=0 \
    git --no-pager -c core.hooksPath=/dev/null -c core.fsmonitor=false -c protocol.allow=never \
        -c submodule.recurse=false -c diff.ignoreSubmodules=all "$@"
}
# A staged nested repository is a submodule, and checking whether one changed
# runs git inside it, with its own config: filters run as the runner.
if grep -q '^160000 ' < <(safe_git ls-files --stage); then
  echo "agent-git: the index holds a nested repository; refusing to run git" >&2
  exit 1
fi
# node_modules is closed to Claude Code's user, but not to git running as the
# runner: a checkout of a tree that holds node_modules files would rewrite them.
holds_node_modules() { grep -qzE '(^|/)node_modules(/|$)'; }
if holds_node_modules < <(safe_git ls-files -z); then
  echo "agent-git: the index holds node_modules files; refusing to run git" >&2
  exit 1
fi
# The unskip H2 cell runs the distribution in dev-dist, built from dist/target,
# as the runner while the agent works.
holds_runner_build() { grep -qzE '^(dev-dist|dist/target)(/|$)'; }
if holds_runner_build < <(safe_git ls-files -z); then
  echo "agent-git: the index holds dev-dist or dist/target files; refusing to run git" >&2
  exit 1
fi
case "$sub" in
  switch)
    start=() create=0 dashdash=0
    for a in "$@"; do
      if [ "$dashdash" = 0 ]; then
        case "$a" in
          --) dashdash=1; continue ;;
          -c|-C|--create) create=1; continue ;;
          -*) continue ;;
        esac
      fi
      if [ "$create" = 1 ]; then create=2; continue; fi
      start+=("$a")
    done
    [ "${#start[@]}" -le 1 ] || { echo "agent-git: switch takes one start point" >&2; exit 2; }
    name=${start[0]:-HEAD}
    rev=$(safe_git rev-parse --verify --quiet --end-of-options "${name}^{commit}") \
      || { echo "agent-git: ${name} is not a commit" >&2; exit 2; }
    # switch looks a name up as a local branch first, then as a remote branch
    # to track, and rev-parse as a tag or commit ID first: check every target
    # the name can mean, so an ambiguous one cannot slip past.
    revs=("$rev")
    while read -r ref; do
      revs+=("$ref")
    done < <(safe_git for-each-ref --format='%(objectname)' --end-of-options \
      "refs/heads/${name}" "refs/remotes/*/${name}")
    for r in "${revs[@]}"; do
      if holds_node_modules < <(safe_git ls-tree -r -z --name-only "${r}^{commit}"); then
        echo "agent-git: ${name} holds node_modules files; refusing to switch to it" >&2
        exit 1
      fi
      if holds_runner_build < <(safe_git ls-tree -r -z --name-only "${r}^{commit}"); then
        echo "agent-git: ${name} holds dev-dist or dist/target files; refusing to switch to it" >&2
        exit 1
      fi
      # Checked out, a gitlink would put a nested repository in the index.
      if grep -qz '^160000 ' < <(safe_git ls-tree -r -z "${r}^{commit}"); then
        echo "agent-git: ${name} holds a nested repository; refusing to switch to it" >&2
        exit 1
      fi
    done
    ;;
  add)
    # An exclusion alone would mean the whole tree, so add it only where the
    # call already names what to stage: a path, or -A/-u.
    has_dashdash=0 scoped=0
    for a in "$@"; do
      if [ "$has_dashdash" = 1 ]; then scoped=1; continue; fi
      case "$a" in
        --) has_dashdash=1 ;;
        -A|--all|-u|--update) scoped=1 ;;
        -*) ;;
        *) scoped=1 ;;
      esac
    done
    if [ "$scoped" = 1 ] && [ "$has_dashdash" = 1 ]; then
      set -- "$@" ':(exclude,glob)**/node_modules/**'
    elif [ "$scoped" = 1 ]; then
      set -- "$@" -- ':(exclude,glob)**/node_modules/**'
    fi
    ;;
esac
safe_git "$sub" "$@"
