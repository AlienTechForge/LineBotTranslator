"""python -m app.smoke: what the deployment runs in the new container."""

import pytest

from app import budget, policy, smoke


@pytest.fixture(autouse=True)
def data_dir(monkeypatch, tmp_path):
    monkeypatch.setenv("LAB_DATA_DIR", str(tmp_path))  # also brings the variable back after the run
    return tmp_path


def test_it_translates_a_picture_and_leaves_the_data_of_the_service_alone(monkeypatch, data_dir, capsys):
    monkeypatch.setenv("LAB_MOCK", "1")
    smoke.main()
    assert "was translated: a_pass, 0.0 USD" in capsys.readouterr().out
    assert not (data_dir / budget.FILE_NAME).exists()


def test_a_picture_that_was_not_translated_is_a_failure(monkeypatch):
    monkeypatch.setattr(policy, "run", lambda *args, **kw: policy.Outcome("error", "a_failed"))
    with pytest.raises(SystemExit, match="not translated: error, a_failed"):
        smoke.main()
