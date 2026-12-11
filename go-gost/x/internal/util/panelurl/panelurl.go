package panelurl

import (
	"errors"
	"net/url"
	"strings"
)

// Endpoint accepts an explicit HTTP(S) address or a legacy host:port.
func Endpoint(address, path string, websocket bool) (*url.URL, error) {
	if !strings.Contains(address, "://") {
		address = "http://" + address
	}
	endpoint, err := url.Parse(address)
	if err != nil || endpoint.Hostname() == "" || endpoint.User != nil ||
		endpoint.RawQuery != "" || endpoint.Fragment != "" {
		return nil, errors.New("invalid panel address")
	}
	switch endpoint.Scheme {
	case "http", "ws":
		endpoint.Scheme = "http"
		if websocket {
			endpoint.Scheme = "ws"
		}
	case "https", "wss":
		endpoint.Scheme = "https"
		if websocket {
			endpoint.Scheme = "wss"
		}
	default:
		return nil, errors.New("unsupported panel address scheme")
	}
	return endpoint.JoinPath(path), nil
}
