# SPDX-License-Identifier: Apache-2.0
#
# Test double of tar for the one-command installation tests on the Amazon Linux images, which come
# without tar and gzip (real hosts have both; never shipped). Python 2.7 and 3, the tarfile module.
# Understands what enroll.sh and the tests use: -tzf F, -xzf F [-C DIR] [members...] and
# -czf F [-C DIR] names... (the bundled options in one word, as written).
import os
import sys
import tarfile


def main(argv):
    if not argv or argv[0] not in ("-tzf", "-xzf", "-czf"):
        sys.stderr.write("fake tar: unsupported: %s\n" % " ".join(argv))
        return 2
    mode = argv[0][1]
    archive = argv[1]
    rest = argv[2:]
    directory = "."
    names = []
    i = 0
    while i < len(rest):
        if rest[i] == "-C":
            directory = rest[i + 1]
            i += 2
            continue
        names.append(rest[i])
        i += 1
    if mode == "c":
        with tarfile.open(archive, "w:gz") as t:
            for n in names:
                t.add(os.path.join(directory, n), arcname=n)
        return 0
    try:
        t = tarfile.open(archive, "r:gz")
    except (tarfile.TarError, IOError, OSError) as e:
        sys.stderr.write("fake tar: %s\n" % e)
        return 2
    with t:
        members = t.getmembers()
        if mode == "t":
            for m in members:
                sys.stdout.write(m.name + ("/" if m.isdir() and not m.name.endswith("/") else "") + "\n")
            return 0
        if names:
            members = [m for m in members if m.name in names]
            if len(members) != len(names):
                sys.stderr.write("fake tar: not found in archive\n")
                return 2
        for m in members:
            if m.name.startswith("/") or ".." in m.name.split("/"):
                sys.stderr.write("fake tar: refusing %s\n" % m.name)
                return 2
        t.extractall(directory, members)
    return 0


sys.exit(main(sys.argv[1:]))
