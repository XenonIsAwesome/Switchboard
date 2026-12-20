import hashlib

from switchboard_gateway.state import State


def test_two_processes_share_one_state_file(tmp_path):
    """`pair` runs in its own process while `run` serves: a secret minted by one must be accepted by the other."""
    serving, cli = State(str(tmp_path)), State(str(tmp_path))
    secret = cli.new_pairing_secret()
    assert serving.consume_pairing_secret(secret) is True
    assert serving.consume_pairing_secret(secret) is False          # single use
    serving.pin_device("dev_1", "Pixel", "KEY")
    assert cli.device_key("dev_1") == "KEY"                         # and the other way round
    cli.drop_device("dev_1")
    assert serving.device_key("dev_1") is None


def test_state_file_is_private_and_identity_is_stable(tmp_path):
    a = State(str(tmp_path))
    assert oct((tmp_path / "state.json").stat().st_mode & 0o777) == "0o600"
    assert State(str(tmp_path)).identity.public == a.identity.public
    assert a.gateway_id.startswith("gw_")
