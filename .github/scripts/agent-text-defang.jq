# agent-text-defang.py's rules for jq, on text flattened to one line: control
# characters become spaces first. test_agent_text_defang.py holds both to the
# same cases. Multi-line text goes through the Python script.
def defang: tostring | gsub("[[:cntrl:]]"; " ")
  | gsub("@(?<c>[A-Za-z0-9_-])"; "@\u200b\(.c)")
  | gsub("#(?<d>[0-9])"; "#\u200b\(.d)")
  | gsub("\\b(?<g>gh-)(?<d>[0-9])"; "\(.g)\u200b\(.d)"; "i")
  | gsub("\\b(?<k>close|fix|resolve)(?<s>[sd]?|e[sd])(?<c>:?[\\s<>(\\[*_`]*[\\s<>(\\[]https?:)"; "\(.k)\u200b\(.s)\(.c)"; "i");
