<?php
declare(strict_types=1);
require __DIR__.'/../app/protocol.php';
require __DIR__.'/../app/diagnostics.php';
function expect(bool $ok): void { if (!$ok) throw new RuntimeException('Failed at '.debug_backtrace()[0]['line']); }
function denied(callable $call,int $code): void {
    try {$call();} catch(DomainException $ex){expect($ex->getCode()===$code);return;}
    throw new RuntimeException('Expected rejection');
}
$root=sys_get_temp_dir().'/govorun-diag-'.bin2hex(random_bytes(8));
putenv('GOVORUN_LOG_DIR='.$root.'/logs');
$db=new PDO('sqlite::memory:');
$db->exec('CREATE TABLE govorun_members(rid TEXT,device TEXT,is_admin INTEGER)');
$a=str_repeat('a',87).'.'.str_repeat('b',87);
$b=str_repeat('c',87).'.'.str_repeat('d',87);
$c=str_repeat('e',87).'.'.str_repeat('f',87);
$room=str_repeat('A',24).'~'.$a;
$room2=str_repeat('B',24).'~'.$c;
foreach([[$room,$a,1],[$room,$b,0],[$room2,$c,1]] as [$r,$id,$isAdmin])
    gv_query($db,'INSERT INTO govorun_members VALUES(?,?,?)',[gv_rid($r),$id,$isAdmin]);
$event=['id'=>'01234567-1234-4321-beef-012345678901','at'=>1700000000000,'code'=>'nsd.discovery.failed','value'=>7,'count'=>0,'error'=>'permission'];
$post=['room'=>$room,'platform'=>'android','version'=>'0.3.0-alpha02','system'=>'36','model'=>'Test Android','events'=>[$event]];
try {
    gv_diag_remove(gv_rid($room));
    expect(!is_dir($root));
    expect(gv_diag_read($db,$a,['room'=>$room])['devices']===[]);
    denied(fn()=>gv_diag_write($db,$c,$post),403);
    denied(fn()=>gv_diag_write($db,$b,array_replace($post,['events'=>[array_merge($event,['text'=>'private chat'])]])),422);
    expect(gv_diag_write($db,$b,$post)['ack']===$event['id']);
    expect(gv_diag_write($db,$b,$post)['ack']===$event['id']);
    denied(fn()=>gv_diag_write($db,$b,array_replace($post,['events'=>[array_merge($event,['trace'=>'secret conversation here'])]])),422);
    $list=gv_diag_read($db,$a,['room'=>$room])['devices'];
    expect(count($list)===1 && $list[0]['device']===$b);
    $read=fn()=>gv_diag_read($db,$a,['room'=>$room,'device'=>$b]);
    expect(count($read()['events'])===1 && $read()['events'][0]['value']===7);
    denied(fn()=>gv_diag_read($db,$b,['room'=>$room]),403);
    denied(fn()=>gv_diag_read($db,$c,['room'=>$room,'device'=>$b]),403);
    denied(fn()=>gv_diag_read($db,$c,['room'=>$room2,'device'=>$b]),403);
    gv_diag_write($db,$c,array_replace($post,['room'=>'']));
    expect(count(gv_diag_read($db,$a,['room'=>$room])['devices'])===1);
    putenv('GOVORUN_DIAGNOSTICS=off');
    denied(fn()=>gv_diag_write($db,$b,$post),409);
    putenv('GOVORUN_DIAGNOSTICS');
    gv_diag_remove(gv_rid($room));
    expect($read()['events']===[]);
    echo "OK · scoped consented reports, retries, isolation, invalid fields, operator switch and removal\n";
} finally {
    if(is_dir($root)){
        $files=new RecursiveIteratorIterator(new RecursiveDirectoryIterator($root,FilesystemIterator::SKIP_DOTS),RecursiveIteratorIterator::CHILD_FIRST);
        foreach($files as $item){$item->isDir()?rmdir($item->getPathname()):unlink($item->getPathname());}
        rmdir($root);
    }
}
