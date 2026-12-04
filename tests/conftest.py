import pytest

from cad.camx_mini import checks


@pytest.fixture(scope="session")
def interference():
    return checks.interference()
