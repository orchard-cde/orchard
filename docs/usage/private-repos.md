# Private Repositories

Orchard can plant a grove from a private GitHub repository over HTTPS using a personal access token (PAT) that you store in the Orchard secret store.

> **Status:** shipped. A repository URL that embeds a password (`https://user:password@github.com/...`) is rejected; a username alone (`https://user@github.com/...`) is accepted. Store the token with `trowel secret set GITHUB_TOKEN` instead.

## Create a token

Use a **fine-grained personal access token** unless your organization requires classic tokens.

1. In GitHub, open **Settings → Developer settings → Personal access tokens → Fine-grained tokens → Generate new token**.
2. **Resource owner:** the user or organization that owns the repository.
3. **Expiration:** pick the shortest lifetime you can live with. You will need to rotate the token when it expires.
4. **Repository access:** choose **Only select repositories** and select only the repositories Orchard should plant. Avoid **All repositories**.
5. **Permissions → Repository permissions → Contents:**
   - **Read-only**. Orchard uses the token only to clone, and a grove never receives it, so write access gives a grove nothing and makes a leaked token more dangerous.

   Metadata (read) is added automatically and is required.
6. Generate the token and copy it. GitHub shows it once.

If the owning organization restricts fine-grained tokens, an organization owner must approve the token under **Organization → Settings → Personal access tokens → Pending requests** before it works. Until approved, clones fail with `Repository not found`, the same error GitHub gives for a repository you cannot see.

### Classic token (fallback)

Use a classic token only if fine-grained tokens are unavailable for the repository. Grant the `repo` scope. This scope covers every private repository your account can access, so it is broader than a fine-grained token.

## Store the token

Store the token in the Orchard secret store with Trowel. Do not put it in the repository URL, a devcontainer file, or a shell command line, because each of those can end up in logs, shell history, or `ps` output.

```bash
trowel secret set GITHUB_TOKEN
```

Trowel prompts for the value. You can also read it from a file or from stdin:

```bash
trowel secret set GITHUB_TOKEN --value-file ~/token.txt
```

Check that it is stored (names and timestamps only; the value is never shown):

```bash
trowel secret list
```

To rotate the token, create a new one and run `trowel secret set GITHUB_TOKEN` again with the new value. Delete the old token in GitHub afterwards. To stop Orchard from using it, run `trowel secret remove GITHUB_TOKEN`.

## Plant a grove from a private repository

Use the plain HTTPS URL, with no credentials in it. Leave out the username as well as any password: write `https://github.com/…`, not `https://user@github.com/…`.

```bash
trowel grove plant https://github.com/your-org/your-private-repo.git --branch main
```

Orchard finds `GITHUB_TOKEN` for your cultivator account and uses it only for the clone. The token is not written into the grove's git configuration.

## Troubleshooting

| Symptom | Likely cause |
|---|---|
| `Repository not found` | The token has no access to this repository, the token is not approved by the organization, or the repository URL is wrong. Check the token's repository selection and the organization approval. |
| Clone fails with an authentication error | `GITHUB_TOKEN` is not stored, or the token expired or was revoked. Run `trowel secret list`, then rotate the token. |
| Grove shows BLIGHTED with a Reason | The clone failed. The Reason is one of `GROVE_CLONE_AUTH_FAILED`, `GROVE_CLONE_FAILED`, or `GROVE_CLONE_TOKEN_INVALID`; the table above explains each cause. |
| Reason `GROVE_CLONE_TOKEN_INVALID` | The stored token contains a newline or carriage return inside its value. Store the token again with `trowel secret set GITHUB_TOKEN` from a file or prompt that contains only the token. |

## Limits of this setup

- Each cultivator stores their own token. Groves cannot share one.
- Prebuilt images are not used for private repositories in this version, so those groves build from source.
- The token is used for cloning only. Whether a grove can push depends on the token's Contents permission and on the grove's git configuration.
