// SPDX-License-Identifier: AGPL-3.0-only

use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::Arc;

use axum::extract::{ConnectInfo, Request, State};
use axum::http::HeaderMap;
use axum::http::uri::Authority;
use axum::middleware::Next;
use axum::response::Response;
use ipnet::IpNet;

#[derive(Debug, Clone, Copy, Default)]
pub struct ClientInfo {
    pub ip: Option<IpAddr>,
    https: bool,
    forwarded_http_host: Option<Ipv4Addr>,
}

impl ClientInfo {
    pub fn secure_cookies(&self, development: bool, lan_http_host: Option<Ipv4Addr>) -> bool {
        let lan_http = lan_http_host.is_some() && self.forwarded_http_host == lan_http_host;
        self.https || !(development || lan_http)
    }
}

pub async fn resolve(State(trusted): State<Arc<Vec<IpNet>>>, mut request: Request, next: Next) -> Response {
    let peer = request.extensions().get::<ConnectInfo<SocketAddr>>().map(|ConnectInfo(addr)| addr.ip());

    let client = client_info(peer, request.headers(), &trusted);
    request.extensions_mut().insert(client);
    next.run(request).await
}

fn client_info(peer: Option<IpAddr>, headers: &HeaderMap, trusted: &[IpNet]) -> ClientInfo {
    let from_proxy = peer.is_some_and(|ip| trusted.iter().any(|net| net.contains(&ip)));
    if !from_proxy {
        return ClientInfo { ip: peer, ..Default::default() };
    }

    let forwarded_ip = last_value(headers, "x-forwarded-for").and_then(|value| value.parse().ok());
    let proto = last_value(headers, "x-forwarded-proto").unwrap_or_default();
    let forwarded_http_host = if proto.eq_ignore_ascii_case("http") {
        last_value(headers, "x-forwarded-host")
            .and_then(|host| host.parse::<Authority>().ok())
            .and_then(|host| host.host().parse().ok())
    } else {
        None
    };

    ClientInfo { ip: forwarded_ip.or(peer), https: proto.eq_ignore_ascii_case("https"), forwarded_http_host }
}

fn last_value<'a>(headers: &'a HeaderMap, name: &str) -> Option<&'a str> {
    headers
        .get_all(name)
        .iter()
        .filter_map(|value| value.to_str().ok())
        .flat_map(|value| value.split(','))
        .map(str::trim)
        .rfind(|value| !value.is_empty())
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::http::HeaderValue;

    fn private() -> Vec<IpNet> {
        vec!["172.16.0.0/12".parse().unwrap()]
    }

    fn forwarded(for_: &str, proto: &str) -> HeaderMap {
        let mut headers = HeaderMap::new();
        headers.insert("x-forwarded-for", HeaderValue::from_str(for_).unwrap());
        headers.insert("x-forwarded-proto", HeaderValue::from_str(proto).unwrap());
        headers
    }

    #[test]
    fn trusted_proxy_forwards_the_nearest_client() {
        let peer = "172.18.0.5".parse().ok();
        let client = client_info(peer, &forwarded("1.1.1.1, 203.0.113.7", "https"), &private());

        assert_eq!((client.ip, client.https), ("203.0.113.7".parse().ok(), true));
    }

    #[test]
    fn production_cookies_only_relax_for_the_configured_lan_http_site() {
        let peer = "172.18.0.5".parse().ok();
        let host = Some(Ipv4Addr::new(192, 168, 10, 5));
        let mut headers = forwarded("192.168.10.8", "http");
        headers.insert("x-forwarded-host", HeaderValue::from_static("192.168.10.5:8082"));
        let http = client_info(peer, &headers, &private());
        assert!(http.secure_cookies(false, None));
        assert!(!http.secure_cookies(false, host));
        assert!(http.secure_cookies(false, Some(Ipv4Addr::LOCALHOST)));
        assert!(client_info(peer, &headers, &[]).secure_cookies(false, host));
        assert!(!http.secure_cookies(true, None));

        headers.insert("x-forwarded-proto", HeaderValue::from_static("https"));
        let https = client_info(peer, &headers, &private());
        assert!(https.secure_cookies(false, host));
        assert!(https.secure_cookies(true, None));
        headers.remove("x-forwarded-proto");
        assert!(client_info(peer, &headers, &private()).secure_cookies(false, host));
    }

    #[test]
    fn untrusted_peer_cannot_spoof_headers() {
        let peer = "198.51.100.1".parse().ok();
        let client = client_info(peer, &forwarded("203.0.113.7", "https"), &private());

        assert_eq!((client.ip, client.https), (peer, false));
    }
}
