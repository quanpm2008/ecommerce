function handler(event) {
    var request = event.request;
    var uri = request.uri;
    // API and payment subpaths have dedicated behaviors; never serve the SPA for private probes.
    if (/^\/(api|pay|internal|actuator|__sim|v1)(\/|$)/.test(uri)) {
        return { statusCode: 404, statusDescription: 'Not Found' };
    }
    if (uri.lastIndexOf('.') <= uri.lastIndexOf('/')) {
        request.uri = '/index.html';
    }
    return request;
}
