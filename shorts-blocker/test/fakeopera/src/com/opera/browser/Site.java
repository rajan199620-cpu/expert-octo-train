package com.opera.browser;

import android.net.Uri;

/** A small single-page site shaped like mobile YouTube. ?v=tab uses only the selected tab; ?v=id only the player id, ?v=vid only a tall video. */
class Site {
    static String html(Uri u) {
        if (!u.getHost().endsWith("youtube.com")) return "<title>Other site</title><script>Fake.at(location.href,0)</script><h1>" + u.getHost() + "</h1><div role=tab aria-selected=true>Shorts</div><div id=shorts-player style='height:90vh'>Cotton shorts</div>";
        return "<!doctype html><meta name=viewport content='width=device-width'><title>YouTube</title><body style='margin:0'><div id=app></div><script>"
            + "const nav=s=>['Home','Shorts','You'].map(t=>`<button role=tab aria-selected=${t==s}>${t}</button>`).join('');"
            + "let n=0;function draw(){const p=location.pathname,q=location.search;let h='';clearInterval(window.tick);"
            + "if(p.startsWith('/shorts')){document.title='Short '+n+' - YouTube';"
            + "if(q.includes('vid')){h='<video controls style=\"width:100vw;height:85vh;background:#000\"></video>'+nav('')}else h=`<div ${q.includes('tab')?'':'id=player-shorts-container'} style='height:85vh;background:#222;color:#fff'>Short ${n}<span id=t></span></div>`+nav(q.includes('id')?'':'Shorts');"
            + "window.tick=setInterval(()=>{const e=document.getElementById('t');if(e)e.textContent=Date.now()},50);}"
            + "else if(p=='/watch'){document.title='Best shorts #shorts - YouTube';h='<div id=player><video controls style=\"width:100vw;height:56vw;background:#000\"></video></div><h1>Best shorts #shorts</h1><button>Like</button><button>Share</button><a href=/shorts/zz>Shorts</a>'+nav('');}"
            + "else{document.title='YouTube';h='<h2>Shorts</h2><div id=shorts-shelf-container style=\"height:60vh\"><a href=/shorts/a1>Short clip</a></div><div style=\"height:200vh\">videos</div>'+nav('Home');}"
            + "document.getElementById('app').innerHTML=h;Fake.at(location.href,(history.state||{d:0}).d)}"
            + "function go(u){history.pushState({d:(history.state||{d:0}).d+1},'',u);draw()}window.onpopstate=draw;draw();"
            + "const w=new URLSearchParams(location.search).get('then');if(w)setTimeout(()=>go(w),1500);"
            + "const s=+new URLSearchParams(location.search).get('swipe');if(s){for(let i=0;i<s;i++){n=i;go('/shorts/s'+i+'?v=x')}}"
            + "</script>";
    }
}
