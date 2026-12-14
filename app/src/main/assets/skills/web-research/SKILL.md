---
name: web-research
description: Use when the user asks a question that needs current information from the internet, or asks you to research, compare or summarize something online.
---

# Web research

1. Break the question into 1-3 focused search queries.
2. Call `web_search` for each query.
3. Pick the 2-4 most relevant, trustworthy results (official sites, docs, reputable news) and read them
   with `fetch_url`. Prefer primary sources.
4. If the pages disagree, say so and prefer the most recent, most authoritative one.
5. Answer concisely in your own words. List the URLs you used at the end under "Sources".
6. If the user wants a file (report, notes, CSV), save it with write_file in the workspace and give the path.
