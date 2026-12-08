# OCI ARM Sniper

Oracle Cloud Always Free ARM (A1.Flex) capacity sniper — automatic VPS creator.

## Features

- **Auto-scan**: Continuously scans OCI for available ARM capacity in `ap-mumbai-1` (Mumbai)
- **Auto-create**: Launches a 4 OCPU / 24 GB RAM VM when capacity opens up
- **Fallback tiers**: If 4 OCPU not available, falls back to 2 OCPU / 12 GB
- **Notifications**: Telegram, Discord, ntfy alerts on success/failure
- **State persistence**: Remembers sweep count across restarts
- **GitHub Actions**: Runs automatically every 4 hours or on manual trigger

## Quick Start

### 1. Generate OCI API Key

1. Go to Oracle Cloud Console → **User Settings** → **API Keys**
2. Click **Add API Key**
3. Copy the **Fingerprint** and **Private Key**
4. Save the private key as a file (e.g., `oci_api_key.pem`)

### 2. Set Up GitHub Secrets

Go to your GitHub repo → **Settings** → **Secrets and variables** → **Actions** → **New repository secret**

Add these secrets:

| Secret Name | Value |
|---|---|
| `OCI_TENANCY_ID` | Your tenancy OCID (from Console) |
| `OCI_USER_ID` | Your user OCID (from Console) |
| `OCI_FINGERPRINT` | The fingerprint from step 1 |
| `OCI_PRIVATE_KEY` | The raw private key (with `\n` for newlines) |
| `TELEGRAM_BOT_TOKEN` | Your Telegram bot token |
| `TELEGRAM_CHAT_ID` | Your Telegram chat ID |

### 3. Run Manually (Optional)

```bash
python oci_arm_sniper.py \
  --tiers 4:24,2:12 \
  --fallback-after 50 \
  --display-name "oracle-arm-1" \
  --boot-volume-gb 50
```

### 4. Run in GitHub Actions

The workflow runs automatically every 4 hours. You can also trigger it manually:

1. Go to **Actions** tab in your repo
2. Click **OCI ARM Sniper** workflow
3. Click **Run workflow** → **Run workflow**

## Configuration

| Parameter | Default | Description |
|---|---|---|
| `--tiers` | `4:24` | Comma-separated OCPU:GB pairs, biggest first |
| `--fallback-after` | `50` | Unlock smaller tier after N sweeps |
| `--interval` | `300` | Seconds between sweeps |
| `--jitter` | `30` | Random +/- seconds on interval |
| `--display-name` | `oracle-arm-1` | Instance name |
| `--boot-volume-gb` | `50` | Boot volume size in GB |

## Notifications

The sniper sends alerts to:

- **Telegram**: Set `TELEGRAM_BOT_TOKEN` and `TELEGRAM_CHAT_ID`
- **Discord**: Set `DISCORD_WEBHOOK_URL`
- **ntfy**: Set `NTFY_URL`

## State File

The sniper saves its state to `.oci_sniper_state.json` in the working directory. This persists sweep counts and misses across restarts.

## Security

- Private key is stored in GitHub Secrets, never in code
- State file is not committed to git (see `.gitignore`)
- SSH keys are read from `~/.ssh/` or set via `OCI_SSH_PUBLIC_KEY`

## Troubleshooting

- **"No public subnet found"**: Create a VCN with Internet Connectivity in Console
- **"No aarch64 Ubuntu image found"**: Try a different region
- **Rate limited**: The sniper backs off automatically on 429 errors
- **Capacity misses**: Check the state file for which ADs are most congested
