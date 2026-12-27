"""Two local repositories and a scripted Responses API peer for native /review."""

import http.server
import json
from pathlib import Path
import re
import secrets
import subprocess
import traceback
from xml.etree import ElementTree as ET


def git(repo, *args):
    return subprocess.check_output(["git", *args], cwd=repo, text=True, timeout=20).strip()


LARGE = ("large-one.txt", "large-two.txt")
BEFORE, AFTER = "before [rename].txt", "after [rename].txt"


def create_project(project: Path):
    idea = project / ".idea"
    idea.mkdir(parents=True)
    (idea / "modules.xml").write_text(
        '<project version="4"><component name="ProjectModuleManager"><modules/></component></project>',
        encoding="utf-8")
    config = ET.Element("project", version="4")
    mappings = ET.SubElement(config, "component", name="VcsDirectoryMappings")
    for name in ("first repo", "second repo"):
        repo = project / name
        ET.SubElement(mappings, "mapping", directory=repo.as_posix(), vcs="Git")
        repo.mkdir()
        git(repo, "init", "-q", "--initial-branch=main", "--object-format=sha1")
        for key, value in (("user.name", "AI Code Fixture"), ("user.email", "fixture@example.invalid"),
                           ("commit.gpgSign", "false"), ("core.autocrlf", "false"),
                           ("core.hooksPath", ".git/no-hooks"), ("core.excludesFile", ".git/local-ignore")):
            git(repo, "config", key, value)
        (repo / ".git/local-ignore").write_bytes(b"ignored.txt\n")
        mixed = repo / "mixed"
        mixed.mkdir()
        (mixed / "eol.txt").write_bytes(b"Same script line\n")
        sample = repo / "sample.txt"
        sample.write_bytes(b"before\n")
        content = "".join(f"Line {i}: {'r' * 64}\n" for i in range(1200))
        (repo / BEFORE).write_bytes(content.encode())
        git(repo, "add", ".")
        git(repo, "commit", "-qm", name)
        git(repo, "switch", "-qc", "fixture-topic")
        (repo / "committed.txt").write_bytes(f"committed in {name}\n".encode())
        git(repo, "add", "committed.txt")
        git(repo, "commit", "-qm", "Topic")
        git(repo, "mv", "--", BEFORE, AFTER)
        (repo / AFTER).write_bytes(content.replace("Line 0:", "Edited line 0:", 1).encode())
        sample.write_bytes(f"staged in {name}\n".encode())
        for path in LARGE:
            (repo / path).write_bytes((f"{path} in {name} " + "x" * 75 + "\n").encode() * 320)
        git(repo, "add", "--", AFTER, "sample.txt", *LARGE)
        sample.write_bytes(f"unstaged in {name}\n".encode())
        (repo / "ignored.txt").write_bytes(b"Ignored content\n")
        (repo / "untracked.txt").write_bytes(f"Untracked source in {name}\n".encode())
        (mixed / "eol.txt").write_bytes(b"Same script line\r\n")
        (mixed / "binary.png").write_bytes(b"\x89PNG\r\n\x1a\n" + bytes(128 * 1024))
        (mixed / "new.txt").write_bytes(b"Untracked text beside binary\n")
    ET.ElementTree(config).write(idea / "vcs.xml", encoding="utf-8")


def snapshot(project):
    # Compare staged entries, not the index's mutable stat cache.
    state = {}
    for repo in project.glob("* repo"):
        state[repo] = (
            git(repo, "ls-files", "--stage"),
            git(repo, "show-ref", "--head"),
            git(repo, "branch", "--show-current"),  # Empty for detached HEAD at the same commit.
        )
        for path in repo.rglob("*"):
            if ".git" not in path.relative_to(repo).parts and path.is_file():
                state[path] = path.read_bytes()
    return state


def message(text):
    return {"type": "message", "id": "msg-" + secrets.token_hex(5), "role": "assistant",
            "phase": "final_answer", "content": [{"type": "output_text", "text": text}]}


def tool_call(case, step, arguments):
    tool = "read_git_status" if step == "status" else "read_git_diff"
    source = (f"const tool = ALL_TOOLS.find(t => t.name.endsWith('aicode_read__{tool}')); "
              f"text(await tools[tool.name]({json.dumps(arguments)}));")
    key = case + "-" + step
    return {"type": "custom_tool_call", "id": "fc-" + key, "call_id": "call-" + key,
            "namespace": "functions", "name": "exec", "input": source}


def tool_result(output, step, error=False):
    for block in output:
        text = block.get("text", "")
        if text.startswith("{"):
            result = json.loads(text)
            if result["isError"] != error:
                raise AssertionError(f"{step}: unexpected tool result {text[:300]}")
            return result["content"][0]["text"]
    raise AssertionError(f"{step}: missing tool result {str(output)[:300]}")


class Review:
    """The CLI supplies the comparison SHA. Only move main inside the second fixture repo."""

    def __init__(self, project, report):
        self.repo = project / "second repo"
        self.base = git(self.repo, "rev-parse", "main")
        self.head = git(self.repo, "rev-parse", "HEAD")
        assert self.base != self.head
        self.report = report
        self.cases = iter(("worktree", "pinned", "drift"))
        self.case = next(self.cases)
        self.complete = False

    def answer(self, inputs):
        user = "\n".join(c["text"] for item in inputs if item.get("role") == "user"
                         for c in item["content"] if c.get("type") == "input_text")
        assert f"<cwd>{self.repo}</cwd>".lower() in user.lower(), "Wrong working directory in Codex"
        case = self.case
        if case is None:
            assert user.endswith("Fixture followup"), "Expected the follow-up prompt"
            self.complete = True
            return message("Followup complete")

        steps = {"status": {}, "diff": {}}
        if case != "drift":
            steps.update(names={"namesOnly": True}, one={"path": LARGE[0]}, two={"path": LARGE[1]})
        if case == "worktree":
            assert "staged, unstaged, and untracked" in user, "Expected uncommitted changes"
            steps.update(sample={"path": "sample.txt"}, untracked={"path": "untracked.txt"},
                         renamed={"paths": [BEFORE, AFTER]}, mixed={"path": "mixed"})
        else:
            match = re.search(r"merge base commit for this comparison is ([a-f0-9]{40})\.", user)
            assert match and match[1] == self.base, "Unexpected merge base in native review prompt"
            if case == "pinned":
                steps["committed"] = {"path": "committed.txt"}
            for step, args in steps.items():
                if step != "status":
                    args["mergeBase"] = match[1]

        outputs = {item["call_id"]: item["output"] for item in inputs
                   if item.get("type") in ("function_call_output", "custom_tool_call_output")}
        results = {}
        for step, args in steps.items():
            key = case + "-" + step
            if "call-" + key not in outputs:
                if (case, step) in (("pinned", "one"), ("drift", "diff")):
                    git(self.repo, "update-ref", "refs/heads/main", self.head, self.base)
                return tool_call(case, step, args)
            results[step] = tool_result(outputs["call-" + key], key, error=step == "diff")

        self.check(results)
        if case != "worktree":
            git(self.repo, "update-ref", "refs/heads/main", self.base, self.head)
        self.case = next(self.cases, None)
        return message(json.dumps({"findings": [], "overall_correctness": "patch is correct",
                                   "overall_explanation": f"Fixture {case} complete",
                                   "overall_confidence_score": 1.0}))

    def check(self, data):
        assert "MM sample.txt" in data["status"] and "namesOnly=true" in data["status"]
        assert all("first repo" not in text for text in data.values()), "First repo leaked into review"
        if self.case == "drift":
            assert "differs from the selected Git comparison" in data["diff"], data["diff"]
            self.report("PASS merge base mismatch rejected before first diff")
            return
        assert "Git returned too much data" in data["diff"], data["diff"]
        names = data["names"]
        for step, path, other in zip(("one", "two"), LARGE, reversed(LARGE)):
            assert path in names and other not in data[step], f"Wrong path selection for {path}"
            expected = (self.repo / path).read_bytes().decode().splitlines()
            added = [line[1:] for line in data[step].splitlines() if line.startswith("+" + path)]
            assert added == expected, f"Incomplete patch for {path} ({len(added)} lines)"
        total = len((data["one"] + data["two"]).encode())
        assert total > 65536, total
        self.report(f"PASS {self.case}: per-file patches, {total} bytes, 640 added lines")
        if self.case == "pinned":
            for key in ("names", "one", "two", "committed"):
                assert data[key].startswith(f"Changes against main (merge base {self.base}):"), key
            assert "committed.txt" in names and "+committed in second repo" in data["committed"]
            self.report("PASS merge base pinned across main advance after namesOnly")
            return
        assert "+staged in second repo" in data["sample"] and "+unstaged in second repo" in data["sample"]
        assert "untracked.txt" in names and "ignored.txt" not in names
        assert "Untracked source in second repo" in data["untracked"]
        assert f"rename from {BEFORE}" in data["renamed"] and f"rename to {AFTER}" in data["renamed"]
        assert "+Edited line 0:" in data["renamed"]
        mixed = data["mixed"]
        assert "-Same script line\n+Same script line\r\n" in mixed, repr(mixed[:300])
        assert "Untracked file: mixed/binary.png\nBinary or non-UTF-8 file. Content omitted." in mixed
        assert "Untracked file: mixed/new.txt\nUntracked text beside binary\n" in mixed
        self.report("PASS second repo: staged/unstaged, rename, untracked, ignored, CRLF and binary")


class LocalModel(http.server.BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def send(self, data, mime):
        self.send_response(200)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        path = self.path.partition("?")[0]
        if path == "/updatePlugins.xml":
            self.send(b"<plugins/>", "application/xml")
        else:
            self.send(b'{"data":[],"models":[]}' if path.endswith("/models") else b'{}', "application/json")

    def do_POST(self):
        if self.path != "/v1/responses":
            self.send_error(404)
            return
        try:
            request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            item = self.server.review.answer(request["input"])
        except Exception:
            self.server.failure = traceback.format_exc()
            self.send_error(400)
            return
        rid = "resp-" + secrets.token_hex(5)
        events = [{"type": "response.created", "response": {"id": rid}}]
        if item["type"] == "message":
            events += [
                {"type": "response.output_item.added", "output_index": 0, "item": {**item, "content": []}},
                {"type": "response.output_text.delta", "item_id": item["id"], "output_index": 0,
                 "content_index": 0, "delta": item["content"][0]["text"]},
            ]
        events += [
            {"type": "response.output_item.done", "output_index": 0, "item": item},
            {"type": "response.completed", "response": {"id": rid, "usage": {
                "input_tokens": 1, "output_tokens": 1, "total_tokens": 2}}},
        ]
        self.send("".join("data: " + json.dumps(e) + "\n\n" for e in events).encode(), "text/event-stream")
