#!/usr/bin/env python3
"""Refuse agent patches that skip, invert or retry Playwright tests.

Usage: oc-agent-test-modifier-scan.py <patch> <forbid|skip>

  forbid  no test.skip may be added (fix, flakiness and review changes)
  skip    test.skip may be added (product-bug skip changes), but only in a
          form the caller's line-based annotation check can see

Reads only the added lines of each hunk. Each run of consecutive added lines
is contiguous in the file, so the run is normalised as one text: whitespace,
newlines and comments between a member access's parts are dropped, optional
chaining and literal bracket access become plain dots. The patterns run on
the run both with and without comments removed, so a mistaken comment strip
can only add a refusal, never hide one. A lexical scan cannot follow every
alias; forms it cannot judge (computed access, re-binding test objects) are
refused instead of being guessed at.

This is defense in depth, not the gate: TypeScript offers more ways to reach
a modifier than any lexical scan can close. Every agent PR opens as a draft,
and the person reviewing it decides.

Prints the reason and exits 1 on a refusal; exits 0 silently otherwise.
"""

import os
import unicodedata
import re
import sys

NAMES = r"test|it|describe"
OBJ = r"(?:" + NAMES + r")"
CHAIN = r"(?:\.[A-Za-z_$][\w$]*)*"
LINE_SKIP = re.compile(r"\b" + OBJ + CHAIN + r"\.skip\b")

CHECKS = [
    (re.compile(r"\\u[0-9A-Fa-f{]|\\x[0-9A-Fa-f]{2}"),
     "the change uses a unicode or hex escape, which can spell an identifier"),
    # Setting a test's expected status marks a failure as expected without a modifier,
    # also through wrapping parentheses, a non-null assertion or a type cast; its
    # status and errors, written in an afterEach, report a failed test as passed.
    # The suite writes none of these fields on any object.
    (re.compile(r"\.\s*(?:expectedStatus|status|errors?)\b(?:\s*\)|\s*!(?!=)|\s+(?:as|satisfies)\s+[^=();]*?(?=\s*\)))*"
                r"\s*(?:[-+*/%&|^]|\*\*|&&|\|\||\?\?|<<|>>>?)?=(?!=)"),
     "the change sets a test's expectedStatus, status or errors"),
    (re.compile(r"\.\s*errors\s*(?:\?\.|!\.|\.)\s*(?:length\s*=(?!=)|(?:splice|pop|shift|fill|copyWithin)\b)"
                r"|\bdelete\s+[^;]*\.\s*(?:expectedStatus|status|errors?)\b"),
     "the change empties or deletes a test's errors or status"),
    # A built-in read by a computed key, or handed out whole, reaches its
    # mutation APIs under a name no rule spells: Object[('a' + 'ssign') as 'assign'].
    (re.compile(r"(?<![\w$.])(?:Object|Reflect|globalThis|global|window|self)\s*(?:\?\.)?\s*\["
                r"|(?:[=(,:?]|\breturn)\s*(?:Object|Reflect|globalThis)\s*(?:[;,)\]}\n]|$)"),
     "the change reads a built-in object by a computed key or hands it out"),
    # A function callback reaches its TestInfo as arguments[1] without naming a
    # second parameter; the suite never reads arguments.
    (re.compile(r"(?<![\w$.])arguments\b"),
     "the change reads a function's arguments object"),
    # A rest parameter reaches TestInfo as rest[0] or args[1] without naming it:
    # after a test or fixture callback's {...} first parameter (and use), or in
    # an unnamed callback. Named helpers such as f(...names: string[]) pass.
    (re.compile(r"\(\s*\{[^{}]*\}\s*(?::[^,()]*)?,\s*(?:[A-Za-z_$][\w$]*\s*(?::[^,()]*)?,\s*)?\.\.\."
                r"|(?:\basync|\bfunction|=>|[(,=:?|&])\s*\(\s*\.\.\.\s*[A-Za-z_$]"),
     "the change declares a rest parameter in a callback"),
    # Specs import shared modules, so an environment write in one file can flip
    # a skip condition in another that the per-file checks never read.
    (re.compile(r"(?:\bprocess\s*\??)?\.\s*env\b\s*(?:\??\.\s*[\w$]+|\[[^\]]*\])+\s*"
                r"(?:(?:[-+*/%&|^]|\*\*|&&|\|\||\?\?|<<|>>>?)?=(?![=>])|\+\+|--)"
                r"|\bdelete\s+process\b|(?<![\w$.])process\s*(?:\?\.)?\s*\["
                r"|(?:[=:?]|\breturn)\s*process\s*(?:[;,)\]}\n]|$)"
                r"|(?:[=(,:?]|\breturn)\s*process\s*\??\.\s*env\s*(?:[;,)\]}\n]|$)"),
     "the change writes the process environment or hands it out"),
    # env taken out of the process module by import or require, under any name,
    # is the same object as process.env and can be written unseen.
    (re.compile(r"\{[^{}]*(?<![\w$.])env\b[^{}]*\}\s*(?:from|=)\s*(?:await\s+)?"
                r"(?:(?:require|import)\s*\(\s*)?['\"`](?:node:)?process['\"`]"),
     "the change takes env out of the process module"),
    # Object.assign(details, {expectedStatus: 'failed'}) sets it without a member
    # write, also through an alias; the suite only ever copies into a new object.
    (re.compile(r"\bObject\s*\.\s*assign\b(?!\s*\(\s*\{\s*\}\s*,)"
                r"|\{[^{}]*(?<![\w$.])assign\b[^{}]*\}\s*=\s*Object\b"),
     "the change copies properties onto an existing object, which can set a test's expectedStatus"),
    (re.compile(r"\b" + OBJ + CHAIN + r"\.(?:fixme|only|fail)\b"),
     "the change adds test.fixme, test.fail or .only"),
    (re.compile(r"\b(?:testInfo|info\(\))\.(?:skip|fixme|fail)\b"),
     "the change adds a testInfo skip, fixme or fail"),
    (re.compile(r"\b(?:" + NAMES + r"|testInfo)(?:\.(?:describe|parallel|serial))*\["),
     "the change uses computed member access on a test object"),
    (re.compile(r"\binfo\(\s*\)[\s)]*\["),
     "the change uses computed member access on a test's info()"),
    (re.compile(r"(?:^|\n)\s*\.(?:skip|fixme|only|fail)\b"),
     "the change adds a test modifier whose object is on an unchanged line"),
    (re.compile(r"(?:^|\n)\s*\[\s*[A-Za-z_$][\w$]*\s*\]\s*\("),
     "the change adds a computed call whose object is on an unchanged line"),
    (re.compile(r"=\s*\(?\s*(?:" + NAMES + r"|testInfo)\s*\)?\s*(?:;|,|\)|\n|$)"),
     "the change re-binds a test object to another name"),
    (re.compile(r"\{[^{}]*\b(?:skip|fixme|only|fail)\b[^{}]*\}\s*=\s*\(?\s*(?:"
                + NAMES + r"|testInfo)\b"),
     "the change destructures a test modifier"),
    (re.compile(r"\{[^{}]*\b(?:" + NAMES + r"|testInfo)\s+as\s+[A-Za-z_$][^{}]*\}"),
     "the change imports a test object under another name"),
    (re.compile(r"\{[^{}]*\b(?:" + NAMES + r"|testInfo)\s*:\s*[A-Za-z_$][\w$]*[^{}]*\}\s*=[^=>]"),
     "the change destructures a test object under another name"),
    # normalise() folds a literal key into ".key", so what is left is a name
    # computed at run time, which can spell a modifier on an aliased object.
    # The suite calls no computed member.
    (re.compile(r"[\w$)\]]\s*\[(?!\s*\d+\s*\])[^\[\]]*\]\s*\.?\s*(?:\(|(?:call|apply|bind)\b)"),
     "the change calls a member whose name is computed"),
    # A namespace import, require() or dynamic import() of anything but a Node
    # built-in or dotenv yields the test object under a name no rule tracks.
    (re.compile(r"\bimport\s*\*\s*as\s+[\w$]+\s+from\s*(['\"`])(?!(?:node:|fs|path|os|crypto|util|dotenv)\1|node:)"
                r"|\brequire\s*\((?!\s*(['\"`])(?:node:[\w/]+|fs|path|os|crypto|util|dotenv)\2\s*\))"
                r"|\bimport\s*\((?![^()]*\)\s*\.\s*[A-Z])"),
     "the change imports a module as a namespace or at run time"),
    # A loader made at run time, such as createRequire from node:module, or
    # code compiled at run time (node:vm, a function constructor), reaches
    # Playwright under a name no rule tracks.
    (re.compile(r"\bcreateRequire\b|(['\"`])(?:node:)?(?:module|vm|worker_threads|child_process|inspector|repl)\1"
                r"|\bmodule\s*\.\s*(?:require|constructor)\b"
                r"|\b(?:runIn(?:This|New)?Context|compileFunction|SourceTextModule|SyntheticModule)\b"
                r"|\bnew\s+(?:[\w$]+\s*\.\s*)?Script\s*\(|\.\s*constructor\s*\("
                r"|\bprocess\s*\.\s*(?:mainModule|binding|dlopen)\b"),
     "the change makes a module loader at run time"),
    # A default export, or a default import from the suite's own files or from
    # Playwright, hands the test object out under any name. The suite's only
    # default export is its config; its default imports of test keep the name.
    # `it` is refused here because the value rule below cannot track it.
    (re.compile(r"\bexport\s+default\b(?!\s*defineConfig\s*\()|\bmodule\.exports\b|\bexports\.[\w$]+\s*="
                r"|\bimport\s+(?:type\s+)?(?!(?:test|describe)\b)[A-Za-z_$][\w$]*\s*(?:,[^;]*?)?"
                r"\bfrom\s*(['\"`])(?:\.|@playwright/)"
                r"|\b(?:import|export)\s*(?:type\s*)?\{[^{}]*\b(?:default\s+as|as\s+default)\b"),
     "the change adds a default export or import"),
    (re.compile(r"(['\"`])(?:skip|fixme|only|fail)\1"),
     "the change names a test modifier in a string"),
    (re.compile(r"\.(?:fixme|only)\b"),
     "the change adds .fixme or .only"),
    (re.compile(r"\bconfigure\s*\("),
     "the change adds a configure() call"),
    (re.compile(r"\b(?:Reflect|Proxy|Function|eval)\b|\.\s*constructor\b|(['\"`])constructor\1"),
     "the change uses reflection or eval, which can reach a test modifier"),
    (re.compile(r"\bObject\s*\.\s*(?:getOwnProperty\w*|getPrototypeOf|setPrototypeOf|definePropert\w*|create\w*)\b"
                r"|__(?:lookup|define)[GS]etter__|__proto__|\bglobalThis\b"),
     "the change uses a property-descriptor API, which can reach a test modifier"),
    # Object.entries/keys/values are common on plain data; on a test object they
    # hand out its modifiers. normalise() has already dropped "(" before a test name.
    (re.compile(r"\bObject\s*\.\s*(?:entries|keys|values|assign)\s*\(?\s*(?:" + NAMES
                + r"|testInfo)\b"),
     "the change enumerates a test object's members"),
    # A name bound to a test object's member, or to the object behind a type
    # cast, can then be indexed by a key no pattern here sees.
    (re.compile(r"=\s*\(?\s*(?:<[^>]*>\s*)?(?:" + NAMES + r"|testInfo)\s*(?:\.|\s(?:as|satisfies)\b)"),
     "the change binds a value taken from a test object"),
    (re.compile(r"\(\s*(?:<[^>]*>\s*)?(?:" + NAMES + r"|testInfo)\s+(?:as|satisfies)\b"
                r"|\(\s*<[^>]*>\s*(?:" + NAMES + r"|testInfo)\b"),
     "the change casts a test object"),
    # An unchanged job.fail() becomes Playwright's expected-failure marker
    # once job is bound to a test object.
    (re.compile(r"(?:(?<![\w$.])job\s*(?::[^=;\n]*)?=(?![=>])|:\s*job\b[^;\n]*?=(?![=>]))"
                r"[^;\n]*\b(?:" + NAMES + r"|testInfo|info)\b"),
     "the change binds job to a test object"),
    (re.compile(r"\.\.\.\s*\(?\s*(?:" + NAMES + r"|testInfo)\b"),
     "the change spreads a test object"),
    # A helper that returns test.info() hands it to callers this scan does not
    # follow; passing it to a call, as in captureScreenshot(page, test.info()), is fine.
    (re.compile(r"(?:\breturn\b|=>|(?<![=!<>])=(?![=>])|[?:\[]|\|\||&&|\?\?)\s*(?:\(\s*)*"
                r"(?:" + NAMES + r")\s*\.\s*info\s*\(\s*\)\s*(?:\)\s*)*"
                r"(?:(?:as|satisfies)\b|[,;:)\]}]|$)", re.M),
     "the change returns a test's info or binds it to a name"),
    # The same TestInfo reached through await, void or a forwarding call such as
    # Promise.resolve(test.info()); reading a member straight off it stays allowed.
    (re.compile(r"(?:\breturn\b|=>|(?<![=!<>])=(?![=>]))[^;\n{}]*?\b(?:" + NAMES + r")"
                r"\s*\.\s*info\s*(?:\?\.\s*)?\(\s*\)(?!\s*!?\s*\??\.\s*[\w$])"),
     "the change binds a test's info through await or a call"),
    # test.info itself, not called, can be stored or passed and called later
    # where this scan cannot see what is done with the TestInfo it returns.
    (re.compile(r"\b(?:" + NAMES + r")\s*(?:\?\.|!\.|\.)\s*info\b(?!\s*(?:\?\.\s*)?\()"),
     "the change takes test.info without calling it"),
    # A destructuring pattern, in an assignment or a parameter list, that takes
    # a modifier by name or by a computed key from whatever it is given.
    # A type annotation may follow the pattern, as in ({skip}: TestInfo) =>.
    (re.compile(r"\{[^{}]*(?:\b(?:skip|fixme|only|fail)\b|\[[^\]]*\]\s*:)[^{}]*\}\s*"
                r"(?::(?:[^=;{}()]|\{[^{}]*\})*)?"
                r"(?:=(?![=>])|(?:,[^()]*)?\)\s*(?::[^=;{()]*)?(?:=>|\{))"),
     "the change destructures a modifier or a computed key"),
    (re.compile(r"\[\s*(?:" + NAMES + r"|testInfo)\s*[\],]|,\s*(?:"
                + NAMES + r"|testInfo)\s*\]"),
     "the change puts a test object in an array"),
]
ANY_SKIP = re.compile(r"\.skip\b")
# A member access left open at the end of a line, continued by the next one.
DANGLING = re.compile(r"(?:\.|\[)\s*$")
# job.fail() is the Zeebe job API; .fail on anything else may be a test modifier.
FAIL = re.compile(r"\.\s*fail\b")
JOB_BEFORE = re.compile(r"(?<![\w$.])job\s*$")
# The exemption trusts the name, so a change that calls job.fail may bind
# "job" only as the job a Zeebe worker hands its callback: anything else
# (const job = test.extend(...), a helper's job parameter, job: TestInfo)
# could be a test.
JOB_DECL = re.compile(r"\b(?:const|let|var|class|function)\s+job\b"
                      r"|(?<![\w$.])job\s*(?:\*\*|<<|>>>?|&&|\|\||\?\?|[-+*/%&|^])?=(?![=>])"
                      r"|(?<![\w$)\]])\[[^\[\]=;]*(?<![\w$.])job\b[^\[\]=;]*\]\s*=(?![=>])"
                      r"|\b(?:const|let|var)\s*[\[{][^=;]*\bjob\b[^=;]*="
                      r"|\bimport\b[^;]*\bjob\b|\bcatch\s*\(\s*job\b|\bas\s+job\b"
                      r"|[{,]\s*job\s*[,}=]|:\s*job\s*[,}=]|\bjob\s*\??\s*:\s*TestInfo\b")
JOB_PARAM = re.compile(r"\((?:[^()]*,)?\s*job\b[^()]*\)\s*(?::[^=;{()]*)?(=>|\{)"
                       r"|(?<![\w$.])job\s*=>")
NOT_PARAMS = re.compile(r"\b(?:if|while|for|switch|return|await|typeof)\s*$")
# An optional property's function type, as in handler?: (job: any) => any.
TYPE_BEFORE = re.compile(r"\?\s*:\s*$")
WORKER_CALLBACK = re.compile(r"(?:\bcreateWorker\s*\((?:[^()]|\([^()]*\))*,"
                             r"|\bcreateWorker\s*\(\s*\{(?:[^{}]|\{[^{}]*\})*?"
                             r"\btaskHandler\s*:(?:\s*[\w$.]+\s*\|\|)?)(?:\s*//[^\n]*\n)*"
                             r"\s*(?:async\s*)?\(?\s*$")
# WORKER_CALLBACK trusts the names too, so a change that calls job.fail must
# take createWorker only from utils/zeebeClient and must not define either.
WORKER_NAMES = r"(?:createWorker|taskHandler)"
WORKER_BIND = re.compile(r"\b(?:const|let|var|class|function)\s+" + WORKER_NAMES + r"\b"
                         r"|\b" + WORKER_NAMES + r"\s*=(?![=>])"
                         r"|\b(?:const|let|var)\s*[\[{][^=;]*\b" + WORKER_NAMES + r"\b[^=;]*="
                         r"|\bas\s+" + WORKER_NAMES + r"\b|\bcreateWorker\s*:|\.taskHandler\b"
                         r"|\b" + WORKER_NAMES + r"\s*\([^()]*\)\s*(?::[^{;]*)?\{")
WORKER_IMPORT = re.compile(r"\bimport\b[^;]*?\b" + WORKER_NAMES + r"\b[^;]*")
ZEEBE_CLIENT = re.compile(r"\bfrom\s*(['\"])(?:\.{1,2}/)*utils/zeebeClient\1")
ZEEBE_CLIENT_PATH = re.compile(r"\bb/(?:\S*/)?utils/zeebeClient\.[jt]s$")
# A changed line of utils/zeebeClient that touches the worker or its job.
ZEEBE_CLIENT_WORKER_LINE = re.compile(r"\b(?:job|createWorker|taskHandler|handler|test|testInfo)\b")

# A string literal, or literals joined with +, that spells a modifier name is
# only useful as a computed key: t['sk' + 'ip'] reaches skip without a call.
LITERAL = r"""'(?:[^'\\\n]|\\.)*'|"(?:[^"\\\n]|\\.)*"|`(?:[^`\\$]|\\.|\$(?!\{))*`"""
LITERAL_CHAIN = re.compile(r"(?:" + LITERAL + r")(?:\s*\+\s*(?:" + LITERAL + r"))*")
MODIFIER_NAMES = {"skip", "fixme", "only", "fail"}
# An existing modifier call whose arguments the change edits, as in a
# test.skip(...) condition rewritten to true.
MODIFIER_OPEN = re.compile(r"\b(?:" + NAMES + r"|testInfo)(?:\.[\w$]+)*?\.(?:skip|fixme|fail|only|slow)\s*\(")


ARRAY_JOIN = re.compile(r"\[\s*((?:" + LITERAL + r")(?:\s*,\s*(?:" + LITERAL + r"))*)\s*,?\s*\]"
                        r"\s*\.\s*join\s*\(\s*(" + LITERAL + r")?\s*\)")


def unquote(part):
    # A backslash before any other character drops out: 's\\kip' is 'skip'.
    return re.sub(r"\\(.)", r"\1", part[1:-1])


def spells_modifier(text):
    spelled = ["".join(unquote(part) for part in re.findall(LITERAL, m.group(0)))
               for m in LITERAL_CHAIN.finditer(text)]
    # ['s', 'kip'].join('') spells a name the same way 's' + 'kip' does.
    spelled += [(unquote(m.group(2)) if m.group(2) else ",").join(
                    unquote(part) for part in re.findall(LITERAL, m.group(1)))
                for m in ARRAY_JOIN.finditer(text)]
    return any(word in MODIFIER_NAMES or word == "expectedStatus" for word in spelled)


# A test callback's second parameter is its TestInfo, whatever it is named:
# test('t', async ({page}, details) => ...); a fixture's is its third, after use:
# async ({}, use, details) => .... A computed write through it can set
# expectedStatus, so the name is treated like testInfo.
# Any parameter may carry a default: async ({}, details = undefined!) => ....
PARAM_DEFAULT = r"(?:\s*=(?!>)[^,()]*(?:\([^()]*\)[^,()]*)*)?"
INFO_PARAM = re.compile(r"\(\s*\{[^{}]*\}\s*(?::[^,()=]*)?" + PARAM_DEFAULT + r",\s*"
                        r"(?:[A-Za-z_$][\w$]*\s*(?::[^,()=]*)?" + PARAM_DEFAULT + r",\s*)?"
                        r"([A-Za-z_$][\w$]*)\s*(?::[^()=]*)?" + PARAM_DEFAULT + r"\)\s*(?:=>|\{)")
# A test status written through a computed key, on whatever object.
STATUS_WRITE = re.compile(r"\]\s*(?:[-+*/%&|^]|\*\*|&&|\|\||\?\?)?=(?!=)\s*(['\"`])"
                          r"(?:passed|failed|timedOut|skipped|interrupted)\1")


# A test object handed out as a value: returned, passed as an argument, put in
# an object, or the result of a ternary or logical expression. Its holder can
# then be indexed by a key no rule sees. Checked before normalise(), which
# drops the parentheses around a lone test name. A derived object such as
# test.extend() counts too. `it` is left out: it is also a common parameter
# name, and the suite imports test.
TEST_VALUE = re.compile(
    r"(?:\breturn\s+|=>\s*|[(,?:\[]\s*|\|\|\s*|&&\s*|\?\?\s*)\(?\s*(?:test|describe)"
    r"(?:\s*\.\s*extend\b"
    r"|(?:\s*\.\s*(?:describe|serial|parallel|step)\b)*"
    r"\s*(?:\)\s*)?(?:\s(?:as|satisfies)\s[^,;)\]}]*)?(?:[,;)\]}\n]|$))"
    r"|\{[^{}]*\b(?:test|describe)\s*[,}]")
# import {test, expect} from '...' and export {test} name test without handing it
# out under another name; a renaming `as` is refused by its own rule.
IMPORT_FROM = re.compile(r"\b(?:import|export)\b[^;'\"`]*?\bfrom\s*(['\"`])[^'\"`\n]*\1"
                         r"|\bexport\s*\{[^{}]*\}")


CAST_ONLY = re.compile(r"\s*(?:typeof\s+)?[\w$.]+(?:\s+(?:as|satisfies)\s[^()]*)?\s*")


def call_result_indexed(text):
    """A call's result, bare or inside a cast, read by a computed key.

    The returned object can be a test object, and the key a modifier built at
    run time. A cast of a plain name, as the suite writes, is allowed."""
    for m in re.finditer(r"\)\s*\[\s*(?![\d'\"`\]])", text):
        depth, i = 0, m.start()
        while i >= 0:
            depth += {")": 1, "(": -1}.get(text[i], 0)
            if depth == 0:
                break
            i -= 1
        if i < 0:
            return True
        before = text[:i].rstrip()
        called = re.search(r"[\w$)\]]$", before) and not re.search(
            r"(?<![\w$.])(?:keyof|typeof|delete|void|return|await|in|of|case|new)$", before)
        if not called and CAST_ONLY.fullmatch(text[i + 1:m.start()]):
            continue
        return True
    return False


ASSIGN_OP = re.compile(r"\s*(?:[-+*/%&|^]|\*\*|&&|\|\||\?\?|<<|>>>?)?=(?![=>])")


def cast_written(text):
    """A computed member written on a parenthesised expression, such as a cast
    (details as Record<string, string>)[key] = value, whose target no rule can name."""
    for m in re.finditer(r"\)\s*\[", text):
        depth, i = 0, m.end() - 1
        while i < len(text):
            depth += {"[": 1, "]": -1}.get(text[i], 0)
            if depth == 0:
                break
            i += 1
        if i < len(text) and text[m.end():i].strip() and ASSIGN_OP.match(text, i + 1):
            return True
    return False


ASSIGNED = re.compile(r"(?<![\w$.])(?:(?:const|let|var)\s+)?([A-Za-z_$][\w$]*)\s*(?::[^=;]*?)?"
                      r"(?:[-+*/%&|^]|\*\*|&&|\|\||\?\?)?=(?![=>])"
                      r"|\b(?:const|let|var)\s*[{\[]([^=]*?)[}\]]\s*(?::[^=;]*?)?=(?![=>])")


# A write to a member, as in process.env.DATABASE = 'RDBMS' or delete obj.key:
# group 1 is the root name, which a condition such as
# test.skip(process.env.DATABASE === 'RDBMS') reads.
MEMBER_WRITE = re.compile(r"(?<![\w$.])([A-Za-z_$][\w$]*)\s*(?:\??\.\s*[\w$]+|\[[^\]]*\])+\s*"
                          r"(?:(?:[-+*/%&|^]|\*\*|&&|\|\||\?\?|<<|>>>?)?=(?![=>])|\+\+|--)"
                          r"|\bdelete\s+([A-Za-z_$][\w$]*)\b")


def modifier_conditions(text):
    """The argument text of each test modifier call in text."""
    out = []
    for m in MODIFIER_OPEN.finditer(text):
        depth, i = 1, m.end()
        while i < len(text) and depth:
            depth += {"(": 1, ")": -1}.get(text[i], 0)
            i += 1
        out.append(text[m.end():i - 1])
    return out


# The checkout of the branch the change applies to, when the caller names it;
# without one the files are looked up relative to the working directory.
TARGET_ROOT = None
NEW_FILES = set()
# A renamed or copied file's destination does not exist before the change:
# its current text is at the source path.
PRE_IMAGE = {}


class TargetUnreadable(Exception):
    pass


def read_target(path):
    """The current text of a file the change touches, or "" for a new file.

    With a target checkout named, a file the change edits must be readable
    there: skipping it would drop the modifier conditions it holds."""
    if not path:
        return ""
    path = PRE_IMAGE.get(path, path)
    full = os.path.join(TARGET_ROOT, path) if TARGET_ROOT else path
    try:
        with open(full, encoding="utf-8", errors="replace") as f:
            return f.read()
    except OSError:
        if TARGET_ROOT and path not in NEW_FILES:
            raise TargetUnreadable(path)
        return ""


# ++ and -- change a binding as surely as an assignment, prefix or postfix,
# through parentheses too: --partitions, (partitions)++.
# Prefix and postfix are matched apart, so `void --x` cannot hide x behind void.
STEPPED = (re.compile(r"(?:\+\+|--)\s*(?:\(\s*)*([A-Za-z_$][\w$]*)"),
           re.compile(r"([A-Za-z_$][\w$]*)\s*(?:\)\s*)*(?:\+\+|--)"))


def condition_binding_changed(patch):
    """Whether a changed line assigns a name that an unchanged test modifier's
    condition reads, as in `const partitions = 1;` under test.skip(partitions < 2).

    The file on disk, when present, supplies conditions outside the hunks; a
    modifier call on a removed line is the change's own unskip and is ignored."""
    files, path, in_hunk = {}, None, False
    for line in patch.split("\n"):
        if line.startswith("diff --git "):
            m = re.match(r"diff --git a/(\S+) b/(\S+)", line)
            path, in_hunk = (m.group(2) if m else None), False
            files.setdefault(path, {"+": [], "-": [], " ": []})
        elif line.startswith("@@ "):
            in_hunk = True
        elif in_hunk and path and line[:1] in ("+", "-", " "):
            files[path][line[0]].append(line[1:])
    for path, lines in files.items():
        removed = {l.strip() for l in lines["-"]}
        added = {l.strip() for l in lines["+"]}
        source = "\n".join(lines[" "] + lines["+"])
        source += "\n" + "\n".join(l for l in read_target(path).split("\n")
                                   if l.strip() not in removed)
        names = set()
        for cond in modifier_conditions(strip_comments(source)):
            names |= set(re.findall(r"(?<![\w$.])[A-Za-z_$][\w$]*", re.sub(LITERAL, " ", cond)))
        if not names:
            continue
        for text in (removed ^ added):
            for m in MEMBER_WRITE.finditer(strip_comments(text)):
                if (m.group(1) or m.group(2)) in names:
                    return True
            for m in ASSIGNED.finditer(strip_comments(text)):
                assigned = {m.group(1)} if m.group(1) else set(
                    re.findall(r"(?<![\w$.:])[A-Za-z_$][\w$]*(?=\s*(?:[,=}\]]|$))", m.group(2)))
                if assigned & names:
                    return True
            if any(m.group(1) in names for stepped in STEPPED
                   for m in stepped.finditer(strip_comments(text))):
                return True
    return False


SUITE_DIR = "c8-orchestration-cluster-e2e-test-suite/"
IDENT = re.compile(r"(?<![\w$.])[A-Za-z_$][\w$]*")


def condition_helpers(prefix):
    """Imported names an existing modifier condition depends on, directly or
    through a local binding, as partitionsCount under
    const partitions = await partitionsCount(request); test.skip(partitions < 2)."""
    tests = os.path.join(TARGET_ROOT or ".", prefix, "tests")
    found = set()
    for dirpath, dirs, filenames in os.walk(tests):
        dirs[:] = [d for d in dirs if d != "node_modules"]
        for name in filenames:
            if not name.endswith(".ts"):
                continue
            try:
                with open(os.path.join(dirpath, name), encoding="utf-8", errors="replace") as f:
                    text = strip_comments(f.read())
            except OSError:
                continue
            # A title or a callback first is a declared test, not a condition.
            conds = [c for c in modifier_conditions(text)
                     if c.strip() and not re.match(r"\s*(?:['\"`]|async\b|function\b|\(|\{)", c)]
            if not conds:
                continue
            names = set(IDENT.findall(re.sub(LITERAL, " ", " ".join(conds))))
            inits = {}
            for m in re.finditer(r"\b(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*(?::[^=;]*)?=(?![=>])([^;]*)", text):
                inits.setdefault(m.group(1), set()).update(IDENT.findall(re.sub(LITERAL, " ", m.group(2))))
            todo = list(names)
            while todo:
                for n in inits.get(todo.pop(), ()):
                    if n not in names:
                        names.add(n)
                        todo.append(n)
            for m in re.finditer(r"\bimport\b([^;]*?)\bfrom\b", text):
                clause = m.group(1)
                found |= set(IDENT.findall(clause)) & names
                # import {partitionsCount as count}: the helper is the exported name.
                for a in re.finditer(r"([A-Za-z_$][\w$]*)\s+as\s+([A-Za-z_$][\w$]*)", clause):
                    if a.group(2) in names:
                        found.add(a.group(1))
    return found - {"import", "type", "as", "from", "test", "expect"}


def declaration_lines(text, name):
    """The line ranges of each top-level declaration of name in text."""
    out = []
    for m in re.finditer(r"\b(?:function\s*\*?\s*" + re.escape(name) + r"\b"
                         r"|(?:const|let|var)\s+" + re.escape(name) + r"\b)", text):
        depth, i, seen = 0, m.end(), False
        while i < len(text):
            c = text[i]
            if c in "([{":
                depth += 1
                seen = seen or c == "{"
            elif c in ")]}":
                depth -= 1
                if depth == 0 and c == "}" and seen and text[m.start():m.start() + 8].startswith("function"):
                    break
            elif c == ";" and depth == 0:
                break
            i += 1
        out.append((text.count("\n", 0, m.start()) + 1, text.count("\n", 0, i) + 1))
    return out


def local_condition_names(text):
    """Names a modifier condition in text depends on, followed through local
    bindings and the bodies of local functions, as unavailable under
    function unavailable() { return false; } test.skip(unavailable())."""
    text = strip_comments(text)
    conds = [c for c in modifier_conditions(text)
             if c.strip() and not re.match(r"\s*(?:['\"`]|async\b|function\b|\(|\{)", c)]
    names = set(IDENT.findall(re.sub(LITERAL, " ", " ".join(conds))))
    lines = text.split("\n")
    todo = list(names)
    while todo:
        name = todo.pop()
        for start, end in declaration_lines(text, name):
            body = "\n".join(lines[start - 1:end])
            for n in IDENT.findall(re.sub(LITERAL, " ", body)):
                if n not in names:
                    names.add(n)
                    todo.append(n)
    return names - {"test", "expect"}


def condition_helper_changed(patch):
    """Whether the change edits a helper that an unchanged modifier condition in
    another file depends on: partitionsCount returning 1 makes
    test.skip(partitions < 2) unconditional without touching the spec."""
    touched, path, old = {}, None, 0
    for line in patch.split("\n"):
        if line.startswith("diff --git "):
            m = re.match(r"diff --git a/(\S+) b/(\S+)", line)
            path = m.group(2) if m else None
            touched.setdefault(path, {"lines": set()})
        elif line.startswith("@@ "):
            m = re.match(r"@@ -(\d+)", line)
            old = int(m.group(1)) if m else 0
        elif path and line[:1] == "-" and not line.startswith("--- "):
            touched[path]["lines"].add(old)
            old += 1
        elif path and line[:1] == "+" and not line.startswith("+++ "):
            touched[path]["lines"].update((old - 1, old))
        elif path and line[:1] == " ":
            old += 1
    helpers = {}
    for path, info in touched.items():
        if not path or not path.endswith((".ts", ".js")):
            continue
        prefix = path[:path.index(SUITE_DIR) + len(SUITE_DIR)] if SUITE_DIR in path else ""
        if prefix not in helpers:
            helpers[prefix] = condition_helpers(prefix)
        target = read_target(path)
        # A helper declared in the file that holds the condition is not imported.
        names = helpers[prefix] | local_condition_names(target)
        if not names:
            continue
        for n in names:
            for start, end in declaration_lines(target, n):
                if any(start <= l <= end for l in info["lines"]):
                    return True
    return False


# Test objects the suite exports under other names; a file can add its own
# aliases, as fixtures.ts imports test as base.
EXPORTED_TEST_NAMES = {"test", "describe", "publicTest"}


def test_bindings(path, patch_lines):
    """The names that hold a test object in one file, after the change: the
    exported ones, renaming imports of them, and objects extended from them."""
    source = strip_comments("\n".join(patch_lines) + "\n" + read_target(path))
    names = set(EXPORTED_TEST_NAMES)
    while True:
        found = set(names)
        for group in re.findall(r"\bimport\s*(?:type\s*)?\{([^{}]*)\}", source):
            for x, y in re.findall(r"([A-Za-z_$][\w$]*)\s+as\s+([A-Za-z_$][\w$]*)", group):
                if x in names:
                    found.add(y)
        for y, x in re.findall(r"\b(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*(?::[^=]*)?=\s*"
                               r"([A-Za-z_$][\w$]*)\s*\.\s*extend\b", source):
            if x in names:
                found.add(y)
        if found == names:
            return names
        names = found


def binding_misused(text, names):
    """A test object, under any of its names, read by a computed key, handed
    out as a value or re-bound."""
    n = "|".join(sorted(map(re.escape, names)))
    return bool(
        re.search(r"(?<![\w$.])(?:" + n + r")\s*(?:!\s*)?(?:\)\s*)?\[\s*(?![\d\]])", text)
        or re.search(r"\(\s*(?:" + n + r")\s+(?:as|satisfies)\s[^()]*\)\s*\[", text)
        or re.search(r"(?:\breturn\s+|=>\s*|[(,?:\[=]\s*|\|\|\s*|&&\s*|\?\?\s*)\(?\s*"
                     r"(?<![\w$.])(?:" + n + r")\s*(?:\)\s*)?(?:\s(?:as|satisfies)\s[^,;)\]}]*)?"
                     r"(?:[,;)\]}\n]|$)", text)
        or re.search(r"\{[^{}]*(?<![\w$.])(?:" + n + r")\s*[,}]", text))


TESTINFO_TYPED = re.compile(r"([A-Za-z_$][\w$]*)\s*\??\s*:\s*(?:import\([^()]*\)\s*\.\s*)?TestInfo\b")


def info_bindings(path, patch_lines):
    """Names a fixture callback in one file gives its TestInfo, including
    callbacks whose header the change leaves untouched, and parameters typed
    TestInfo."""
    source = normalise(strip_comments("\n".join(patch_lines) + "\n" + read_target(path)))
    return set(INFO_PARAM.findall(source)) | set(TESTINFO_TYPED.findall(source))


def info_receivers(sources, infos):
    """Functions some call in the changed files hands a TestInfo to, as in
    mark(test.info()) or captureScreenshot(page, testInfo)."""
    n = "|".join(sorted(map(re.escape, infos | {"testInfo"})))
    arg = r"(?:test\s*\.\s*info\s*\(\s*\)|(?:" + n + r"))(?:\s+as\s+[\w$.<>\[\]]+)*"
    return set(re.findall(r"(?<![\w$.])([A-Za-z_$][\w$]*)\s*(?:<[^<>()]*>)?\s*\("
                          r"(?:[^()]*,)?\s*" + arg + r"\s*[,)]", sources))


def helper_params(text, receivers, rest_only=False):
    """Parameter names of the functions in text that receive a TestInfo; with
    rest_only, just their rest parameters, whose every element may be one."""
    if not receivers:
        return set()
    r = "|".join(sorted(map(re.escape, receivers)))
    params = set()
    for m in re.finditer(r"(?:\bfunction\s*\*?\s*(?:" + r + r")|(?<![\w$.])(?:" + r + r")\s*[:=]\s*(?:async\s*)?"
                         r"(?:function\s*\*?\s*)?|(?<![\w$.])(?:async\s+)?(?:" + r + r"))\s*(?:<[^<>()]*>)?"
                         r"\s*\(([^()]*(?:\([^()]*\)[^()]*)*)\)", text):
        for part in m.group(1).split(","):
            name = re.match(r"\s*(\.\.\.)?\s*([A-Za-z_$][\w$]*)", part)
            if name and (name.group(1) or not rest_only):
                params.add(name.group(2))
    return params


def info_binding_indexed(text, names):
    """A TestInfo, under a name its file gives it, read by a computed key."""
    if not names:
        return False
    n = "|".join(sorted(map(re.escape, names)))
    return bool(re.search(r"(?<![\w$.])(?:" + n + r")[\s)!]*\[\s*(?![\d\]])", text))


def rest_indexed(text, names):
    """A rest parameter that receives a TestInfo, read at any index: a[0] is
    the TestInfo itself, so a literal index counts too."""
    if not names:
        return False
    n = "|".join(sorted(map(re.escape, names)))
    return bool(re.search(r"(?<![\w$.])(?:" + n + r")[\s)!]*\[", text))


def info_rebound(text, names, params=()):
    """A TestInfo bound to another name or returned: writes through the copy
    would escape every rule here. names are a file's TestInfo bindings; params
    are parameters of helpers some call hands a TestInfo, which may also take
    page objects, so reading fields out of them by destructuring stays allowed."""
    def bound(group, destructure):
        n = "|".join(sorted(map(re.escape, group)))
        lead = r"(?:(?<![=!<>])=(?![=>])|\breturn\b|=>|\|\||&&|\?\?|[?:\[])" if destructure \
            else r"(?:(?<![=!<>}\]\s])\s*=(?![=>])|\breturn\b|=>|\|\||&&|\?\?|[?:\[])"
        return bool(re.search(lead + r"\s*(?:\(\s*)*(?<![\w$.])(?:" + n + r")\s*(?:\)\s*)*"
                              r"(?:(?:as|satisfies)\b|[,;:)\]}]|$)", text, re.M)
                    or destructure and re.search(r"\{[^{}]*(?<![\w$.])(?:" + n + r")\s*\}\s*=(?![=>])", text))
    strong = set(names) | set(INFO_PARAM.findall(text)) | {"testInfo"}
    weak = set(params) - strong
    return bound(strong, True) or bool(weak) and bound(weak, False)


def non_ascii_identifier(text):
    """A character outside ASCII that JavaScript accepts in a name: a letter,
    a combining mark, a digit, a connector or a zero-width joiner. Dashes and
    emoji, which the suite writes in text, are none of these."""
    return any(ord(c) > 127 and (c.isalpha() or c in "\u200c\u200d"
                                 or unicodedata.category(c) in ("Mn", "Mc", "Nd", "Pc", "Nl"))
               for c in text)


def derived_names(source, names):
    """Names declared from an expression that mentions a test object, such as
    const check = (() => base.extend({}))(), or functions that return one:
    handed to another file, the object keeps its modifiers under a name that
    file does not track."""
    n = "|".join(sorted(map(re.escape, names)))
    found = set()
    for m in re.finditer(r"\b(?:const|let|var)\s+([A-Za-z_$][\w$]*)\b[^=;]*?=(?![=>])([^;]*)", source):
        if re.search(r"(?<![\w$.])(?:" + n + r")\b", m.group(2)):
            found.add(m.group(1))
    returned = re.compile(r"\breturn\s*\(?\s*(?:" + n + r")\b(?!\s*\??\.\s*(?!extend\b)[\w$])")
    for m in re.finditer(r"\bfunction\s*\*?\s*([A-Za-z_$][\w$]*)\s*\([^)]*\)[^{]*\{", source):
        depth, i = 1, m.end()
        while i < len(source) and depth:
            depth += {"{": 1, "}": -1}.get(source[i], 0)
            i += 1
        if returned.search(source[m.end():i]):
            found.add(m.group(1))
    return found


def exports_renamed(text, names):
    """export {publicTest as check}, or exporting a file's own alias such as
    export const check = base.extend({}): another file's tracking would not
    know the name."""
    n = "|".join(sorted(map(re.escape, names)))
    local = "|".join(sorted(map(re.escape, names - EXPORTED_TEST_NAMES)))
    return bool(re.search(r"\bexport\s*(?:type\s*)?\{[^{}]*(?<![\w$.])(?:" + n + r")\s+as\s", text)
                or re.search(r"\bexport\s+default\s+\(?\s*(?:" + n + r")\b", text)
                or (local and (
                    re.search(r"\bexport\s+(?:declare\s+)?(?:(?:const|let|var)\s+|(?:default\s+)?"
                              r"(?:async\s+)?function\s*\*?\s*)(?:" + local + r")\b", text)
                    or re.search(r"\bexport\s*(?:type\s*)?\{[^{}]*(?<![\w$.])(?:" + local
                                 + r")\s*(?:[,}]|\bas\b)", text))))


RUNTIME_MODIFIER = re.compile(r"\b(?:" + NAMES + r"|testInfo)(?:\.[\w$]+)*?\.(?:skip|fixme|fail)\s*\(")
CONTROL = re.compile(r"\b(?:if|else|switch|case|default|for|while|do|try|catch|finally|return|break|continue|throw)\b"
                     r"|[{}?]|&&|\|\|")


def guard_lines(text):
    """Lines that guard a runtime modifier call in text: those of each block
    enclosing it (its opening and closing braces), and those between the
    innermost opening brace and the call, where an early return could sit."""
    lines = set()
    for m in RUNTIME_MODIFIER.finditer(text):
        if re.match(r"\s*(?:['\"`]|async\b|function\b|\()", text[m.end():]):
            continue
        line_of = lambda i: text.count("\n", 0, i) + 1
        depth, i, innermost = 0, m.start() - 1, None
        while i >= 0:
            c = text[i]
            if c == "}":
                depth += 1
            elif c == "{":
                if depth:
                    depth -= 1
                else:
                    innermost = innermost or i
                    d, j = 1, m.end()
                    while j < len(text) and d:
                        d += {"{": 1, "}": -1}.get(text[j], 0)
                        j += 1
                    lines.update((line_of(i), line_of(j - 1)))
            i -= 1
        if innermost is not None:
            lines.update(range(line_of(innermost), line_of(m.start()) + 1))
    return lines


def modifier_guard_removed(patch):
    """Whether the change deletes control flow that guards an unchanged runtime
    modifier call: removing the if (...) { and } around test.skip(true, ...)
    makes it unconditional without touching the call."""
    files, path, old = {}, None, 0
    for line in patch.split("\n"):
        if line.startswith("diff --git "):
            m = re.match(r"diff --git a/(\S+) b/(\S+)", line)
            path = m.group(1) if m else None
            files.setdefault(path, {})
        elif line.startswith("@@ "):
            m = re.match(r"@@ -(\d+)", line)
            old = int(m.group(1)) if m else 0
        elif path and line[:1] == "-" and not line.startswith("--- "):
            files[path][old] = line[1:]
            old += 1
        elif path and line[:1] == " ":
            old += 1
    for path, removed in files.items():
        hits = [n for n, l in removed.items()
                if CONTROL.search(re.sub(LITERAL, " ", strip_comments(l)))]
        if hits and guard_lines(read_target(path)) & set(hits):
            return True
    return False


def removed_retries(patch):
    """Whether the change deletes a retries setting from a file that calls
    configure(): removing {retries: 0} brings back the suite's default retry."""
    files, path, in_hunk = {}, None, False
    for line in patch.split("\n"):
        if line.startswith("diff --git "):
            m = re.match(r"diff --git a/(\S+) b/(\S+)", line)
            path, in_hunk = (m.group(1) if m else None), False
            files.setdefault(path, {"-": [], " ": []})
        elif line.startswith("@@ "):
            in_hunk = True
        elif in_hunk and path and line[:1] in ("-", " "):
            files[path][line[0]].append(line[1:])
    for path, lines in files.items():
        removed = normalise(strip_comments("\n".join(lines["-"])))
        if not RETRIES.search(removed):
            continue
        source = "\n".join(lines[" "] + lines["-"]) + "\n" + read_target(path)
        if CONFIGURE.search(normalise(strip_comments(source))):
            return True
    return False


def info_alias_indexed(text):
    for name in set(INFO_PARAM.findall(text)):
        if re.search(r"(?<![\w$.])" + re.escape(name) + r"[\s)!]*\[", text):
            return True
    return False


def track_modifier_call(state, line, unchanged):
    """Text of a modifier call still open after this line, and whether that
    call opened on an unchanged line; (None, False) once it has closed."""
    text, from_context = state
    norm = normalise(strip_comments(line))
    opened = None
    for opened in MODIFIER_OPEN.finditer(norm):
        pass
    if opened:
        text, from_context = norm[opened.end():], unchanged
    elif text is not None:
        text += "\n" + norm
    else:
        return None, False
    if call_closed(text):
        return None, False
    return text, from_context


def call_closed(text):
    """Whether text, which follows a call's "(", closes that call. Brackets in
    strings do not count; those in a template's ${...} do."""
    depth, quote, stack, i = 1, None, [], 0
    while i < len(text):
        c = text[i]
        if quote:
            if c == "\\":
                i += 1
            elif quote == "`" and text.startswith("${", i):
                stack.append(depth)
                quote, i = None, i + 1
            elif c == quote:
                quote = None
            elif c == "\n" and quote != "`":
                quote = None
        elif c in "'\"`":
            quote = c
        elif c == "}" and stack and depth == stack[-1]:
            stack.pop()
            quote = "`"
        else:
            depth += (c == "(") - (c == ")")
            if depth == 0:
                return True
        i += 1
    return False

_CALL_STATES = {}


def call_state_before(diff_line, start):
    """track_modifier_call() state after the target file's lines before line
    `start`, all of them unchanged by the hunk that starts there."""
    m = re.match(r"diff --git a/(\S+) b/\S+", diff_line or "")
    if not m:
        return None, False
    states = _CALL_STATES.get(m.group(1))
    if states is None:
        states, state = [(None, False)], (None, False)
        for text in read_target(m.group(1)).split("\n"):
            state = track_modifier_call(state, text, True)
            states.append(state)
        _CALL_STATES[m.group(1)] = states
    return states[min(max(start - 1, 0), len(states) - 1)]

_LEX_STATES = {}


def lex_state_before(diff_line, start):
    """lex_state() after the target file's lines before line `start`, all of
    them unchanged by the hunk that starts there."""
    m = re.match(r"diff --git a/(\S+) b/\S+", diff_line or "")
    if not m:
        return "code"
    states = _LEX_STATES.get(m.group(1))
    if states is None:
        states, state = ["code"], "code"
        for text in read_target(m.group(1)).split("\n"):
            state = lex_state(text, state)
            states.append(state)
        _LEX_STATES[m.group(1)] = states
    return states[min(max(start - 1, 0), len(states) - 1)]

CONFIGURE = re.compile(r"\bconfigure\s*\(")
# A key named retries: bare, quoted, or a literal computed key, which
# normalise() has already turned into ".retries" after "{" or ",".
RETRIES = re.compile(r"(?:(?<![.\w$])(['\"`]?)retries\1|[{,]\s*\.retries)\s*[:,}]")


# Inside configure(...), a spread or a key computed from anything but a literal
# can set retries without spelling it; such keys cannot be classified safely.
OPAQUE_OPTION = re.compile(r"\.\.\.|\[[^\[\]]*\]\s*:")


def track_configure_call(text, line):
    """Text of a configure( call still open after this line, or None."""
    norm = normalise(strip_comments(line))
    opened = None
    for opened in CONFIGURE.finditer(norm):
        pass
    if opened:
        text = norm[opened.end():]
    elif text is not None:
        text += "\n" + norm
    else:
        return None
    return None if call_closed(text) else text


def configure_option_opaque(patch):
    """Whether an added or removed line inside a configure( call, or the
    line that opens one, holds a spread or a computed key. The call may open
    above the hunk, so the target file's lines before it are replayed."""
    path, in_hunk = None, False
    old = new = None
    for line in patch.split("\n"):
        if line.startswith("diff --git "):
            m = re.match(r"diff --git a/(\S+) b/\S+", line)
            path, old, new, in_hunk = (m.group(1) if m else None), None, None, False
        elif line.startswith("@@ "):
            in_hunk = True
            m = re.match(r"@@ -(\d+)", line)
            start, state = int(m.group(1)) if m else 1, None
            for text in read_target(path).split("\n")[:max(start - 1, 0)]:
                state = track_configure_call(state, text)
            old = new = state
        elif in_hunk and line[:1] in ("+", "-", " "):
            before = new if line[0] == "+" else old
            after = track_configure_call(before, line[1:])
            if line[0] != " ":
                norm = normalise(strip_comments(line[1:]))
                opened = None
                for opened in CONFIGURE.finditer(norm):
                    pass
                inside = norm[opened.end():] if opened else (norm if before is not None else "")
                if OPAQUE_OPTION.search(inside):
                    return True
            if line[0] in (" ", "+"):
                new = after if line[0] == "+" else track_configure_call(new, line[1:])
            if line[0] in (" ", "-"):
                old = after if line[0] == "-" else track_configure_call(old, line[1:])
    return False


def strip_comments(text):
    """Drop // and /* */ comments, leaving string, template and regex contents."""
    out, i, n = [], 0, len(text)
    quote = None
    while i < n:
        c = text[i]
        if quote:
            out.append(c)
            if c == "\\" and i + 1 < n:
                out.append(text[i + 1])
                i += 2
                continue
            if c == quote or (c == "\n" and quote != "`"):
                quote = None
            i += 1
            continue
        if c in "'\"`":
            quote = c
            out.append(c)
            i += 1
            continue
        if c == "/" and not text.startswith("//", i) and not text.startswith("/*", i):
            start = text.rfind("\n", 0, i) + 1
            end = text.find("\n", i)
            line = text[start:n if end < 0 else end]
            if regex_ambiguous(line, i - start):
                # Keeping every comment can only show more to the checks.
                return text
            if regex_allowed(line, i - start) and regex_end(line, i - start) > 0:
                j = start + regex_end(line, i - start)
                out.append(text[i:j])
                i = j
                continue
        if text.startswith("//", i):
            j = text.find("\n", i)
            i = n if j < 0 else j
            continue
        if text.startswith("/*", i):
            j = text.find("*/", i + 2)
            i = n if j < 0 else j + 2
            out.append(" ")
            continue
        out.append(c)
        i += 1
    return "".join(out)


def strip_comments_naive(text):
    """Drop comments without tracking quotes.

    strip_comments() cannot tell a regex literal such as /'/ from a string,
    so a quote inside one would hide a later comment from it.
    """
    return re.sub(r"//[^\n]*", "", re.sub(r"/\*.*?(?:\*/|$)", " ", text, flags=re.S))


def normalise(text):
    text = re.sub(r"\[\s*(['\"`])([A-Za-z_$][\w$]*)\1\s*\]", r".\2", text)
    # Unwraps (testInfo) but not a call's argument list, as in mark(testInfo).
    text = re.sub(r"(?<![\w$)\]])(\s*)\(\s*(" + NAMES + r"|testInfo)\s*(?:as\s+\w+\s*)?\)", r"\1\2", text)
    # An optional call, f?.(x), calls f like f(x) does.
    text = re.sub(r"\s*\?\.\s*\(", "(", text)
    text = re.sub(r"\s*(?:\?\.|!\.|\.)\s*", ".", text)
    text = re.sub(r"\.\s*\[", "[", text)
    text = re.sub(r"(\w)\s+\[", r"\1[", text)
    return text


def added_runs(patch):
    """Runs of added lines, and per file whether a hunk calls configure(.

    A `retries` key added inside a configure({...}) block whose opening line
    is unchanged has the call only on a context line, so context counts.
    """
    runs, cur, in_hunk = [], [], False
    configure_files, path, prev_context = set(), None, ""
    modifier_arg_files, closed = set(), (None, False)
    old_call = new_call = closed
    lexed = "code"
    # Only "\n" ends a diff line; splitlines() would also break on \v, \f
    # and others, cutting an added line before its modifier.
    for line in patch.split("\n"):
        if line.startswith("diff --git "):
            # A run that ends a file belongs to that file, not the next one.
            if cur:
                runs.append((path, cur))
                cur = []
            in_hunk = False
            path, prev_context = line, ""
            old_call = new_call = closed
        elif line.startswith("@@ "):
            in_hunk, prev_context = True, ""
            # A hunk can start inside a modifier call whose opening line it
            # does not show, so the call's state is read from the file.
            m = re.match(r"@@ -(\d+)", line)
            old_call = new_call = call_state_before(path, int(m.group(1)) if m else 1)
            lexed = lex_state_before(path, int(m.group(1)) if m else 1)
            if cur:
                runs.append((path, cur))
                cur = []
            continue
        if in_hunk and line[:1] in (" ", "+", "-") and CONFIGURE.search(normalise(line[1:])):
            configure_files.add(path)
        if in_hunk and line[:1] in ("+", "-"):
            # Inside a call that opened on an unchanged line: a removed
            # modifier (an unskip) or a new one is judged elsewhere.
            if (new_call if line[0] == "+" else old_call)[1]:
                modifier_arg_files.add(path)
        if in_hunk and line[:1] in (" ", "+"):
            new_call = track_modifier_call(new_call, line[1:], line[0] == " ")
        if in_hunk and line[:1] in (" ", "-"):
            old_call = track_modifier_call(old_call, line[1:], line[0] == " ")
        if in_hunk and line.startswith("+"):
            if not cur and DANGLING.search(strip_comments(prev_context)):
                cur.append(".")  # the added text continues a member access
            if not cur or cur == ["."]:
                if lexed == "comment":
                    # The run starts inside a /* */ comment opened on an unchanged
                    # line, so its text is comment until the comment closes.
                    cur.append("/*")
            lexed = lex_state(line[1:], lexed)
            cur.append(line[1:])
            continue
        if in_hunk and line.startswith(" "):
            # Unchanged text that starts inside a /* */ comment is read as one.
            context = ("/*" if lexed == "comment" else "") + line[1:]
            lexed = lex_state(line[1:], lexed)
        # A removed line is not in the new code, and a blank or comment-only
        # unchanged line adds nothing to it: neither ends a run of added text.
        if in_hunk and (line.startswith("-") or (
                line.startswith(" ") and not strip_comments(context).strip())):
            # The run keeps the unchanged text, so a */ on it still closes a
            # comment the run opened.
            if cur and line.startswith(" "):
                cur.append(line[1:])
            continue
        if in_hunk and line.startswith(" "):
            prev_context = context
        if cur:
            runs.append((path, cur))
            cur = []
    if cur:
        runs.append((path, cur))
    return runs, configure_files, modifier_arg_files


def removal_exposes_code(patch):
    """Whether a removed line could turn unchanged lines into live code.

    Deleting an unbalanced comment delimiter, an unclosed template literal or
    a string line continuation exposes unchanged lines, such as a
    commented-out test.skip, that the added-text scan never sees.
    """
    in_hunk = False
    for line in patch.split("\n"):
        if line.startswith("diff --git "):
            in_hunk = False
        elif line.startswith("@@ "):
            in_hunk = True
        elif in_hunk and line.startswith("-"):
            text = line[1:]
            if (text.count("/*") != text.count("*/") or text.count("`") % 2
                    or text.rstrip().endswith("\\")):
                return True
    return False


# A "/" starts a regex literal, not a division, after these (or at the start
# of a line): otherwise a "/*" or a quote inside the regex reads as a comment
# or string opener, and the line's real state is lost.
_REGEX_AFTER = set("(,=:[!&|?{};+-*%<>~^")
_REGEX_KEYWORDS = {"return", "typeof", "case", "do", "else", "in", "of", "void",
                   "yield", "await", "delete", "instanceof", "new", "throw"}


def regex_end(line, i):
    """Index just past the regex literal starting at line[i] == "/", or -1 if
    it does not close on this line (regex literals cannot span lines)."""
    j, n, in_class = i + 1, len(line), False
    while j < n:
        c = line[j]
        if c == "\\":
            j += 2
            continue
        if in_class:
            in_class = c != "]"
        elif c == "[":
            in_class = True
        elif c == "/":
            return j + 1
        j += 1
    return -1


def regex_ambiguous(line, i):
    """Whether a "/" at line[i], in code, could start either a regex literal
    or a division, as after ")" in if (x) /[/*]/.test(s) against (a) / b, and
    the two readings lex the rest of the line differently."""
    before = line[:i].rstrip()
    if before and before[-1] not in ")}":
        return False
    end = regex_end(line, i)
    return end > 0 and any(t in line[i + 1:end - 1] for t in ("/*", "//", "'", '"', "`"))


def regex_allowed(line, i):
    """Whether a "/" at line[i], in code, starts a regex literal."""
    before = line[:i].rstrip()
    if not before:
        return True
    if before[-1] in _REGEX_AFTER:
        return True
    word = re.search(r"[A-Za-z_$][\w$]*$", before)
    return bool(word) and word.group(0) in _REGEX_KEYWORDS


def lex_state(line, state):
    """The lexer state after one line: "code", "comment" (inside /* */),
    "template" (inside a template literal) or "unknown", from a "/" that
    regex_ambiguous() cannot read on, to the end of the file. Strings and
    regex literals close on their line."""
    i, n = 0, len(line)
    while i < n:
        if state == "unknown":
            return state
        if state == "comment":
            j = line.find("*/", i)
            if j < 0:
                return state
            state, i = "code", j + 2
        elif state == "template":
            if line[i] == "\\":
                i += 2
            elif line[i] == "`":
                state, i = "code", i + 1
            else:
                i += 1
        elif line.startswith("//", i):
            return state
        elif line.startswith("/*", i):
            state, i = "comment", i + 2
        elif line[i] == "/" and regex_ambiguous(line, i):
            return "unknown"
        elif line[i] == "/" and regex_allowed(line, i) and regex_end(line, i) > 0:
            i = regex_end(line, i)
        elif line[i] == "`":
            state, i = "template", i + 1
        elif line[i] in "'\"":
            q, i = line[i], i + 1
            while i < n and line[i] != q:
                i += 2 if line[i] == "\\" else 1
            i += 1
        else:
            i += 1
    return state


def context_state_changed(patch):
    """Whether an added or removed line puts an unchanged line shown in a hunk
    into, or out of, a comment or template literal, as an added "/*" above an
    unchanged if (...) { line does to a test.skip guarded by it."""
    in_hunk, old, new = False, "code", "code"
    for line in patch.split("\n"):
        if line.startswith("diff --git "):
            in_hunk = False
        elif line.startswith("@@ "):
            in_hunk, old, new = True, "code", "code"
        elif in_hunk and line[:1] == " ":
            if old != new or "unknown" in (old, new):
                return True
            old = new = lex_state(line[1:], old)
        elif in_hunk and line[:1] == "-":
            old = lex_state(line[1:], old)
        elif in_hunk and line[:1] == "+":
            new = lex_state(line[1:], new)
    return False


def worker_context_changed(patch):
    """Whether a hunk shows a job.fail() call or removes a worker callback line."""
    in_hunk = False
    for line in patch.split("\n"):
        if line.startswith("diff --git "):
            in_hunk = False
        elif line.startswith("@@ "):
            in_hunk = True
        elif in_hunk and line[:1] in (" ", "-") and (
                re.search(r"\bjob\s*(?:\?\.|!\.|\.)\s*fail\b", line[1:])
                or (line[0] == "-" and re.search(r"\b(?:createWorker|taskHandler)\b", line[1:]))):
            return True
    return False


def zeebe_client_worker_change(patch):
    """Whether a changed line of utils/zeebeClient touches the worker."""
    in_file = False
    for line in patch.split("\n"):
        if line.startswith("diff --git "):
            in_file = bool(ZEEBE_CLIENT_PATH.search(line))
        elif (in_file and line[:1] in ("+", "-") and not line.startswith(("+++", "---"))
              and ZEEBE_CLIENT_WORKER_LINE.search(line[1:])):
            return True
    return False


def main():
    global TARGET_ROOT
    if len(sys.argv) not in (3, 4) or sys.argv[2] not in ("forbid", "skip"):
        sys.exit("usage: oc-agent-test-modifier-scan.py <patch> <forbid|skip> [<target checkout>]")
    if len(sys.argv) == 4:
        TARGET_ROOT = sys.argv[3]
        if not os.path.isdir(TARGET_ROOT):
            print("the target checkout to check the change against is missing")
            sys.exit(1)
    with open(sys.argv[1], encoding="utf-8", errors="replace") as f:
        # U+FEFF is whitespace in JavaScript but not to Python's \s.
        patch_text = f.read().replace("\ufeff", " ")
    NEW_FILES.update(re.findall(r"^diff --git a/\S+ b/(\S+)\n(?:(?:old|new) mode \d+\n)*"
                                r"(?:new file mode|(?:index [^\n]*\n)?--- /dev/null)",
                                patch_text, re.M))
    for block in re.split(r"^(?=diff --git )", patch_text, flags=re.M):
        src = re.search(r"^(?:rename|copy) from (.+)$", block, re.M)
        dst = re.search(r"^(?:rename|copy) to (.+)$", block, re.M)
        if src and dst:
            PRE_IMAGE[dst.group(1)] = src.group(1)
    try:
        scan(patch_text)
    except TargetUnreadable as e:
        print(f"the change edits {e}, which the target checkout does not hold to check")
        sys.exit(1)


def scan(patch_text):
    runs, configure_files, modifier_arg_files = added_runs(patch_text)

    line_skips = norm_skips = 0
    job_fail = foreign_job = foreign_worker = False
    foreign_job_files = set()
    retries_files = set()
    file_lines, cur_path, in_hunk = {}, None, False
    for line in patch_text.split("\n"):
        if line.startswith("diff --git "):
            cur_path, in_hunk = line, False
        elif line.startswith("@@ "):
            in_hunk = True
        elif in_hunk and line[:1] in (" ", "+"):
            file_lines.setdefault(cur_path, []).append(line[1:])
    bindings, infos, info_names, exportable, rest_infos = {}, {}, {}, {}, {}
    all_sources, all_infos = [], set()
    for path, lines in file_lines.items():
        m = re.match(r"diff --git a/\S+ b/(\S+)", path or "")
        text = "\n".join(lines) + "\n" + read_target(m.group(1) if m else None)
        all_sources.append(normalise(strip_comments(text)))
        all_infos |= info_bindings(m.group(1) if m else None, lines)
    receivers = info_receivers("\n".join(all_sources), all_infos)
    for path, run in runs:
        if path not in bindings:
            m = re.match(r"diff --git a/\S+ b/(\S+)", path or "")
            bindings[path] = test_bindings(m.group(1) if m else None, file_lines.get(path, []))
            exportable[path] = bindings[path] | derived_names(
                strip_comments("\n".join(file_lines.get(path, [])) + "\n"
                               + read_target(m.group(1) if m else None)), bindings[path])
            info_names[path] = info_bindings(m.group(1) if m else None, file_lines.get(path, []))
            helper_text = normalise(strip_comments("\n".join(file_lines.get(path, []))))
            infos[path] = info_names[path] | helper_params(helper_text, receivers)
            rest_infos[path] = helper_params(helper_text, receivers, rest_only=True)
        line_skips += sum(len(LINE_SKIP.findall(line)) for line in run)
        # \r, U+2028 and U+2029 end a line in JavaScript.
        raw = re.sub("[\r\u2028\u2029]", "\n", "\n".join(run))
        if DANGLING.search(strip_comments(raw)) or run[0] == ".":
            print("the change leaves a member access open across an unchanged line")
            sys.exit(1)
        # A non-ASCII letter can name an identifier no rule here spells, as in
        # import {test as 测试}; text and comments may still use them.
        if any(non_ascii_identifier(re.sub(LITERAL, " ", t))
               for t in (strip_comments(raw), strip_comments_naive(raw))):
            print("the change uses a non-ASCII letter outside strings and comments")
            sys.exit(1)
        if any(TEST_VALUE.search(IMPORT_FROM.sub(" ", t))
               for t in (strip_comments(raw), strip_comments_naive(raw))):
            print("the change hands a test object out as a value")
            sys.exit(1)
        if any(call_result_indexed(t)
               for t in (strip_comments(raw), strip_comments_naive(raw))):
            print("the change reads a call's result by a computed key")
            sys.exit(1)
        if any(exports_renamed(t, exportable[path])
               for t in (strip_comments(raw), strip_comments_naive(raw))):
            print("the change exports a test object under another name")
            sys.exit(1)
        if any(binding_misused(IMPORT_FROM.sub(" ", t), bindings[path])
               for t in (strip_comments(raw), strip_comments_naive(raw))):
            print("the change reads a test object by a computed key or hands it out as a value")
            sys.exit(1)
        if any(cast_written(t) for t in (strip_comments(raw), strip_comments_naive(raw))):
            print("the change writes a computed member of a cast or parenthesised expression")
            sys.exit(1)
        variants = [normalise(raw), normalise(strip_comments(raw)),
                    normalise(strip_comments_naive(raw))]
        for text in variants:
            for pattern, reason in CHECKS:
                if pattern.search(text):
                    print(reason)
                    sys.exit(1)
            if info_rebound(text, info_names[path], infos[path]):
                print("the change binds a test's info to another name or returns it")
                sys.exit(1)
            if (info_alias_indexed(text) or info_binding_indexed(text, infos[path])
                    or rest_indexed(text, rest_infos[path]) or STATUS_WRITE.search(text)):
                print("the change writes a computed member of a test's info")
                sys.exit(1)
            if spells_modifier(text):
                print("the change spells a test modifier name in a string")
                sys.exit(1)
            for m in FAIL.finditer(text):
                if not JOB_BEFORE.search(text[:m.start()]):
                    print("the change adds .fail on an object other than a Zeebe job")
                    sys.exit(1)
                job_fail = True
            if JOB_DECL.search(text):
                foreign_job = True
                foreign_job_files.add(path)
            if (WORKER_BIND.search(text)
                    or any(not ZEEBE_CLIENT.search(m.group(0))
                           for m in WORKER_IMPORT.finditer(text))):
                foreign_worker = True
            for m in JOB_PARAM.finditer(text):
                prefix = text[:m.start()]
                if (m.group(1) == "{" and NOT_PARAMS.search(prefix)) or TYPE_BEFORE.search(prefix):
                    continue
                if not WORKER_CALLBACK.search(prefix):
                    foreign_job = True
                    foreign_job_files.add(path)
            if len(ANY_SKIP.findall(text)) != len(LINE_SKIP.findall(text)):
                print("the change adds .skip on an object other than test")
                sys.exit(1)
            if CONFIGURE.search(text):
                configure_files.add(path)
            if RETRIES.search(text):
                retries_files.add(path)
        norm_skips += max(len(LINE_SKIP.findall(t)) for t in variants)

    # Unchanged job.fail() calls may sit under a new binding: refused when the
    # patch adds or shows one, or rewrites a worker callback they may sit in.
    # The job.fail() call the new binding reaches may sit outside every hunk,
    # so the files that bind job are read whole from the target checkout.
    for path in foreign_job_files:
        m = re.match(r"diff --git a/\S+ b/(\S+)", path or "")
        if re.search(r"\bjob\s*(?:\?\.|!\.|\.)\s*fail\b",
                     normalise(strip_comments(read_target(m.group(1) if m else None)))):
            job_fail = True
    if foreign_job and (job_fail or worker_context_changed(patch_text)):
        print("the change binds job outside a Zeebe worker callback")
        sys.exit(1)
    # A re-bound worker helper turns unchanged job.fail() calls in its
    # callbacks into test modifiers, so it is refused whatever else changes.
    if foreign_worker or zeebe_client_worker_change(patch_text):
        print("the change defines or re-binds the Zeebe worker helper")
        sys.exit(1)

    if removal_exposes_code(patch_text):
        print("the change removes a comment or template delimiter, which can expose unchanged code")
        sys.exit(1)
    if context_state_changed(patch_text):
        print("the change adds or removes a comment or template delimiter around unchanged code")
        sys.exit(1)
    if configure_option_opaque(patch_text):
        print("the change adds a spread or computed key to a configure() call")
        sys.exit(1)
    if removed_retries(patch_text):
        print("the change removes a Playwright retries setting")
        sys.exit(1)
    # A configure({...}) block can open more lines above an added key than the
    # hunk shows, so a file the hunks do not show calling it is read whole.
    for path in retries_files - configure_files:
        m = re.match(r"diff --git a/\S+ b/(\S+)", path or "")
        if CONFIGURE.search(normalise(strip_comments(read_target(m.group(1) if m else None)))):
            configure_files.add(path)
    if configure_files & retries_files:
        print("the change sets Playwright retries")
        sys.exit(1)
    if sys.argv[2] == "forbid" and condition_binding_changed(patch_text):
        print("the change assigns a name that an existing test modifier's condition reads")
        sys.exit(1)
    if sys.argv[2] == "forbid" and modifier_guard_removed(patch_text):
        print("the change removes control flow in a file with a runtime test modifier")
        sys.exit(1)
    if sys.argv[2] == "forbid" and condition_helper_changed(patch_text):
        print("the change edits a helper that an existing test modifier's condition depends on")
        sys.exit(1)
    if sys.argv[2] == "forbid" and modifier_arg_files:
        print("the change edits the arguments of an existing test modifier call")
        sys.exit(1)
    if sys.argv[2] == "forbid" and norm_skips:
        print("the change adds test.skip")
        sys.exit(1)
    if norm_skips != line_skips:
        print("the change splits a test.skip across lines or comments")
        sys.exit(1)


if __name__ == "__main__":
    main()
