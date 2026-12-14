# iOS Remote Device Server [![Build Status](https://travis-ci.org/badoo/ios-device-server.svg?branch=master)](https://travis-ci.org/badoo/ios-device-server)

A server for managing, booting, and controlling simulators and physical devices on the macOS host it runs on. One server instance manages one host.

## Features
- Enables control of simulators and devices connected to the host
- Enables tests to run using simulators and devices of that host
- Enables custom actions on simulators like clearing safari cookies or fast reset of a simulator
- Hides away satisfying desired capabilities, i.e. based on requested model or os will pick a matching simulator or device

## Requirements
### Java
* [Download](http://google.com/#q=download+java+se) and install Java SDK 10
* set environment variable JAVA_HOME
```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 10 -F)
```

### Dependencies

Device Server uses `xcrun simctl`, `xcrun devicectl`, [go-ios](https://github.com/danielpaulus/go-ios), libimobiledevice and other tools under the hood.

See [CHANGELOG.md](CHANGELOG.md) for API and configuration changes.

To install dependencies run:

```bash
brew update
brew bundle
```

#### Simulators

It might take some time to build dependencies used for physical devices. You can skip it by running following instead:

```bash
brew update
brew bundle --file="homebrew/Brewfile"
```

#### Devices

Some of the dependencies needed for physical devices have outdated stable releases and have to be installed from the latest head.

After installing Brewfile you might still need to run

```bash
brew upgrade usbmuxd libimobiledevice --fetch-HEAD
```

## Usage

Build and run Device Server
```bash
./bootstrap.sh
cd device-server
./run_device_server.sh
``` 

Allocate Device
```bash
curl -X POST -d '{"model":"iPhone 6", "headless":false}' http://localhost:4567/devices
```

Query Device Server
```bash
curl http://localhost:4567/status
curl http://localhost:4567/devices
```

Release device by reference
```bash
curl -X DELETE http://localhost:4567/devices/${DEVICE_REF}
```

## Authentication

Without an `auth` block in the config every request runs as `anonymous` with every scope, as in earlier versions.
With it, requests send `Authorization: Bearer <token>`; `GET /status`, `/status/health` and
`/status/health/metrics` stay open.

```json
{
  "auth": { "required": true, "tokens_file": "/usr/local/etc/device-server/tokens.json", "default_lease_quota": 3 },
  "artifacts": {
    "allowed_hosts": ["ci.example.com"],
    "allowed_path_prefixes": ["/repository/download/Project_SimulatorApp"]
  }
}
```

The tokens file holds token hashes, never tokens, and must be readable by the server's user only (`chmod 600`).
The server re-reads it when it changes, so tokens rotate without a restart; `token_sha256` may also be a list, so
an old and a new token work side by side during a rotation.

```json
{
  "principals": [
    { "name": "ci", "token_sha256": "<sha256 hex>", "scopes": ["lease", "tests"], "lease_quota": 9 },
    { "name": "ops", "token_sha256": "<sha256 hex>", "scopes": ["admin"] }
  ]
}
```

```bash
token=$(openssl rand -hex 32)
printf %s "$token" | shasum -a 256
```

| Scope | Allows |
|---|---|
| `lease` | create, list, drive and release its own leases (`/devices/**`) |
| `tests` | test runs |
| `admin` | everything, including other principals' leases, `GET /status/config`, `POST /quitquitquit`, `POST`/`DELETE /pool`, `deploy_app`, `reset_app_bundle_cache`, `DELETE /devices/{ref}/force` |

A principal without scopes gets 403 everywhere. A lease belongs to the principal that created it; others get 403. `DELETE /devices` releases the caller's leases only.
A principal holding `lease_quota` live leases gets 429 on the next create. During a rollout, `"required": false`
lets requests without a valid token run as `anonymous` with `anonymous_scopes` (default `["lease"]`).

Mutating calls and rejected calls are logged by the `audit` logger with principal, method, path, lease, status and
client IP. Route it to its own appender in the logback config to keep the events apart.

`deploy_app` downloads only from `artifacts.allowed_hosts` (absent: any http(s) host except loopback and
link-local addresses) and checks every redirect,
caps download and unzipped size, and accepts an optional `"sha256"` that the archive must match (422 otherwise).

Ruby sample
```ruby
require 'ios-device-server-client/remote_device'

server_url = 'http://localhost:4567'

provider = IosDeviceServerClient::DeviceProvider.new(server_url)

rv = provider.create(model: 'iPhone 6', os: 'iOS 11.4', headless: false)
remote_device = IosDeviceServerClient::RemoteDevice.new(server_url, rv['ref'])

begin
  remote_device.await(timeout: 30)
  remote_device.open_url('https://github.com/badoo/ios-device-server')
  readline
ensure
  remote_device.release
end
```


- [ ] command line utility will be published soon
