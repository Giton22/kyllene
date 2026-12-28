// Only the image result leaves this page. The source is data, never markup or executable text.
(async () => {
    let result = "failed";
    try {
        const {source, theme} = document.body.dataset;
        const text = new TextDecoder().decode(Uint8Array.from(atob(source), c => c.charCodeAt(0)));
        mermaid.initialize({
            startOnLoad: false, securityLevel: "strict", suppressErrorRendering: true,
            theme, htmlLabels: false, flowchart: {htmlLabels: false}, maxEdges: 150
        });
        const {svg} = await mermaid.render("diagram", text);
        const root = new DOMParser().parseFromString(svg, "image/svg+xml").documentElement;
        const {width, height} = root.viewBox.baseVal;
        if (!(width > 0 && height > 0 && width <= 4096 && height <= 4096)) throw Error();
        const scale = Math.min(2, 1600 / width, 1600 / height, Math.sqrt(1200000 / (width * height)));
        const canvas = document.createElement("canvas");
        canvas.width = Math.ceil(width * scale);
        canvas.height = Math.ceil(height * scale);
        root.setAttribute("width", canvas.width);
        root.setAttribute("height", canvas.height);
        root.style.maxWidth = "none";
        const image = new Image();
        image.src = "data:image/svg+xml;charset=utf-8," + encodeURIComponent(new XMLSerializer().serializeToString(root));
        await image.decode();
        canvas.getContext("2d").drawImage(image, 0, 0);
        result = canvas.toDataURL().split(",")[1];
    } catch { /* The source remains visible. */ }
    if (window.cefQuery) window.cefQuery({request: result});
    else window.previewResult = result;
})();
