# Server of the online mode

One Python file without dependencies (Python 3.9 or newer). It knows who is online and passes the messages between two connected phones. The only thing it stores is the name and the friends of each user, in one small JSON file (`/var/lib/cubiclink/cubiclink.json`).

## Install or update

Copy this folder to the server and run `sudo sh install.sh`. It runs as a systemd service with its own user and limits of memory and CPU, and it only listens on `127.0.0.1:8870`.

## HTTPS

The app needs HTTPS, so a web server has to pass a domain or subdomain to that port. With Caddy, which also gets the certificate:

```
cubes.example.com {
    reverse_proxy 127.0.0.1:8870
}
```

With nginx (get the certificate with certbot):

```
server {
    server_name cubes.example.com;
    location / {
        proxy_pass http://127.0.0.1:8870;
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";
        proxy_read_timeout 120s;
    }
}
```

Then compile the app with that domain: `./gradlew assembleRelease -PlinkHost=cubes.example.com`. If you sign it with another key, set the SHA-256 of its certificate in `CUBICLINK_CERT` so that Android opens the invitations directly with the app.
