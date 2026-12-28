# develop sync

`develop` in this fork is [GregHib/void](https://github.com/GregHib/void) `main` plus every open pull request that
isn't a draft, for testing them together. They are merged in number order. A workflow on this branch rebuilds and force-pushes it daily at 10:17 UTC, or from
Actions > Rebuild develop > Run workflow.

- Never branch from `develop` or commit to it, the next rebuild drops the commit. Fix the pull request's own branch.
- The run summary lists skipped pull requests. A red run after a push means `develop` doesn't build or a test fails.
- Pull requests by HarleyGilpin and GregHib are always included. For anyone else's, review it and add its number and
  commit to `approved-prs.txt`.

## Running it on Coolify

Once the tests pass, the server is published as `ghcr.io/harleygilpin/void:develop`, and as `develop-<commit>` to go
back to an older build.

1. In Coolify choose + New > Docker Compose Empty and paste `coolify.yml`.
2. Set `ADMIN_NAME` to the account which should be an admin. Log in with it first, anyone else could claim the name.
3. For the website and web client, set the `void` service's domain with the internal port, `https://play.example.com:8080`.
4. Open TCP port 43594 in the server's firewall for the game client, then deploy.

To update, use Pull latest and restart. Accounts are files in the `saves` volume: back it up, and don't copy saves from
here to another world, pull requests can still change what they save.

## Fixing a conflict

1. Run `./sync.sh --resolve`. It stops at the first conflict without a recorded fix.
2. Fix the files in `work/`, then `git add` and `git commit` them there. Git records the fix in `rr-cache/`.
3. Repeat until it finishes, then commit `rr-cache/` to this branch and push.

If a merge also needs changes in files which didn't conflict, put them in `fixups/<PR number>.patch` (`git diff` in
`work/`). It's applied right after that pull request. Delete the patch once the pull request itself has the change.
