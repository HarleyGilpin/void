"""Generate data/bot/ai/chat_categories.toml from a QuickChatDefinitions dump.

Walks the quick chat menu tree and splits any branch whose subtree exceeds the
Choice option cap, so every category can be offered in one question.
"""
import re, sys
CAP = 255
dump, out = sys.argv[1], sys.argv[2]

opt = re.compile(r'QuickChatOptionDefinition\(id=(\d+), optionText=(.*?), quickReplyOptions=(\[.*?\]|null), navigateChars=(\[.*?\]|null), dynamicData=(\[.*?\]|null), staticData=(\[.*?\]|null)\)')
# The phrase toString is mislabelled as QuickChatOptionDefinition; match its real shape and
# ignore the empty definitions the dumper prints for unused ids.
phr = re.compile(r'QuickChatOptionDefinition\(id=(\d+), stringParts=\[(.*?)\], options=')
nodes, phrases = {}, set()
for line in open(dump, errors="replace"):
    m = opt.search(line)
    if m:
        ids = lambda g: [int(x) for x in re.findall(r'\d+', g)] if g != "null" else []
        nodes[int(m.group(1))] = {"title": m.group(2), "subs": ids(m.group(3)), "phrases": ids(m.group(5))}
        continue
    p = phr.search(line)
    if p and p.group(2).strip():
        phrases.add(int(p.group(1)))

children = set()
for n in nodes.values():
    children.update(n["subs"])
roots = sorted(i for i in nodes if i not in children)

def collect(i, seen):
    if i in seen or i not in nodes:
        return []
    seen.add(i)
    out = list(nodes[i]["phrases"])
    for s in nodes[i]["subs"]:
        out += collect(s, seen)
    return out

buckets = []
def split(i, path):
    ph = collect(i, set())
    label = " > ".join(path + [nodes[i]["title"]])
    if len(ph) <= CAP or not nodes[i]["subs"]:
        if ph:
            buckets.append((label, sorted(set(ph))))
        return
    if nodes[i]["phrases"]:
        buckets.append((label + " (general)", sorted(set(nodes[i]["phrases"]))))
    for s in nodes[i]["subs"]:
        split(s, path + [nodes[i]["title"]])

for r in roots:
    split(r, [])

# A phrase reached from two menus would be offered twice in one question.
seen, deduped = set(), []
for label, ids in buckets:
    unique = [i for i in ids if i not in seen]
    seen.update(unique)
    if unique:
        deduped.append((label, unique))
orphans = sorted(phrases - seen)
if orphans:
    deduped.append(("Other", orphans))

with open(out, "w") as f:
    f.write("# Quick chat categories, generated from the game's own menu tree.\n")
    f.write("# Regenerate: python3 gen_categories.py <QuickChatDefinitions dump> <this file>\n")
    f.write(f"# Branches over {CAP} phrases are split so each category fits one Choice question.\n")
    f.write("# Ids only; the text comes from the cache at runtime. Local only, gitignored.\n")
    for label, ids in deduped:
        f.write(f'\n["{label}"]\nids = [\n')
        for i in range(0, len(ids), 15):
            f.write("    " + ", ".join(str(x) for x in ids[i:i + 15]) + ",\n")
        f.write("]\n")
print(f"categories={len(deduped)} phrases={len(seen)} orphans={len(orphans)} largest={max(len(i) for _,i in deduped)}")
