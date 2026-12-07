<?php
declare(strict_types=1);
require __DIR__.'/../app/releases.php';

function expect_release(bool $ok): void {
    if(!$ok) throw new RuntimeException('check failed at '.debug_backtrace()[0]['line']);
}

$config=['secret'=>str_repeat('x',64),'chat_id'=>42,'repo'=>'studio/radio','repo_id'=>9];
$event=['action'=>'published','repository'=>['id'=>9,'full_name'=>'studio/radio','private'=>false],
    'release'=>['id'=>51,'tag_name'=>'v0.2.0-alpha02','draft'=>false,'prerelease'=>true,
        'body'=>'https://untrusted.invalid','assets'=>[['name'=>'Govorun-0.2.0-alpha02.apk',
            'state'=>'uploaded','browser_download_url'=>'https://untrusted.invalid/trojan']]]];
$dir=sys_get_temp_dir().'/gv-releases-'.bin2hex(random_bytes(8));
mkdir($dir,0700);
$sent=0;
$send=function(array $cfg,array $msg)use(&$sent):int {
    $sent++;
    expect_release($msg['chat_id']===42 && str_contains($msg['text'],'0.2.0-alpha02'));
    expect_release(!str_contains(json_encode($msg),'untrusted'));
    expect_release($msg['reply_markup']['inline_keyboard'][0][0]['url']===
        'https://github.com/studio/radio/releases/download/v0.2.0-alpha02/Govorun-0.2.0-alpha02.apk');
    return 123;
};
$deliver=function(array $e,string $kind='release',?string $signature=null,?callable $sender=null)
    use($config,$dir,$send) {
    $raw=json_encode($e,JSON_THROW_ON_ERROR);
    $sig=$signature??'sha256='.hash_hmac('sha256',$raw,$config['secret']);
    return gv_release($config,$dir,$kind,$raw,$sig,$sender??$send);
};
try {
    expect_release($deliver($event,'release','sha256=bad')==='denied');
    expect_release($deliver($event,'ping')==='pong');
    expect_release($deliver($event,'push')==='ignored');
    $other=$event;
    $other['repository']['id']=12;
    expect_release($deliver($other)==='ignored');
    $other=$event;
    $other['release']['draft']=true;
    expect_release($deliver($other)==='ignored');
    $other=$event;
    $other['release']['tag_name']='v1/../../malicious';
    expect_release($deliver($other)==='ignored');
    $other=$event;
    $other['action']='edited';
    expect_release($deliver($other)==='ignored' && $sent===0);
    $failed=false;
    try {
        $deliver($event,'release',null,fn()=>throw new RuntimeException('timeout'));
    } catch(RuntimeException $e) { $failed=$e->getMessage()==='timeout'; }
    expect_release($failed);
    expect_release($deliver($event)==='sent');
    expect_release($deliver($event)==='duplicate' && $sent===1);
    echo "Webhook tests passed\n";
} finally {
    foreach(glob($dir.'/*') as $path) unlink($path);
    rmdir($dir);
}
