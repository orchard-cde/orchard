#!/bin/sh
set -e
cat > /usr/local/share/hello-entrypoint.sh <<'SCRIPT'
#!/bin/sh
echo started >> /var/lib/hello/starts
SCRIPT
chmod 755 /usr/local/share/hello-entrypoint.sh
