"""Generate evaluation material without contacting the application or a model."""
import argparse
from pathlib import Path
from subprocess import run
import sys

TEST = Path(__file__).resolve().parent.parent


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--snapshot', type=Path, help='optional private snapshot for the 290-observation simulation')
    args = cli.parse_args()
    local = TEST / '.local'
    local.mkdir(mode=0o700, exist_ok=True)
    builds = TEST / 'content/v1'

    def execute(script, *arguments):
        run([sys.executable, str(script), *map(str, arguments)], cwd=TEST.parent.parent, check=True)

    execute(TEST / 'validate.py')
    execute(builds / 'build_articles.py', '--source-output', local / 'generated-source', '--archives', local / 'v1-article-import')
    execute(builds / 'build_supplement.py', local / 'v1-supplement')
    for profile in ('core-v1', 'mixed-v1', 'bounded-v1', 'conflict-v1', 'edit-v1', 'permission-v1'):
        target = TEST / 'runs/prepared' / profile
        if (target / 'run.json').exists():
            continue
        execute(TEST / 'run_plan.py', target, '--profile', profile)
    if args.snapshot:
        execute(TEST / 'simulate-run.py', TEST / 'runs/prepared-simulated', '--snapshot', args.snapshot.resolve())


if __name__ == '__main__':
    main()
