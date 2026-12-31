# Contributing to RAM Burn Relay

Thanks for helping improve **RAM Burn Relay**! All contributions are welcome — bug fixes, docs improvements, UI tweaks, and tests.

## Quick Setup
```bash
git clone https://github.com/imursatyam/ram-burn-relay.git
cd ram-burn-relay

# Run all Python tests
python3 -m unittest discover -s server -p "test_*.py" -v
python3 -m unittest discover -s cli -p "test_*.py" -v
```

## Pull Request Checklist
- Keep changes focused and small.
- Run the unit tests above before opening a PR.
- Do **not** add CAPTCHA, login-wall, or rate-limit bypasses.
- Never commit secrets, cookies, or personal API keys.

## License
By contributing, you agree your contributions are licensed under the [GNU AGPL-3.0](LICENSE).
