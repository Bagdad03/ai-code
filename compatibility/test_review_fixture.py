import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

if __spec__ and __spec__.parent:
    from .review_fixture import git, snapshot
else:
    from review_fixture import git, snapshot


class SnapshotTest(unittest.TestCase):
    def test_detects_detached_head_at_same_commit(self):
        env = {k: v for k, v in os.environ.items() if not k.upper().startswith("GIT_")}
        env.update(GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1")
        with patch.dict(os.environ, env, clear=True), TemporaryDirectory() as directory:
            project = Path(directory)
            repo = project / "second repo"
            repo.mkdir()
            git(repo, "init", "-q", "--initial-branch=main")
            git(repo, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                "commit", "-qm", "Initial", "--allow-empty")
            attached = snapshot(project)

            git(repo, "switch", "-q", "--detach", "HEAD")
            self.assertNotEqual(snapshot(project), attached)

            git(repo, "switch", "-q", "main")
            self.assertEqual(snapshot(project), attached)


if __name__ == "__main__":
    unittest.main()
