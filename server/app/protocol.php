<?php
declare(strict_types=1);

// Говорун. Разработка Саида Нигматулина.
function gv64(string $raw): string {
    return rtrim(strtr(base64_encode($raw), '+/', '-_'), '=');
}
function gv_decode(string $raw): string {
    return base64_decode(strtr($raw, '-_', '+/'), true) ?: '';
}
function gv_json(mixed $v): string {
    return json_encode($v, JSON_THROW_ON_ERROR | JSON_UNESCAPED_SLASHES | JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_LINE_TERMINATORS);
}
function gv_require(bool $condition, int $status = 422): void {
    if (!$condition) {
        throw new DomainException('invalid', $status);
    }
}
function gv_query(PDO $db, string $sql, array $args = []): PDOStatement {
    $stmt = $db->prepare($sql);
    $stmt->execute($args);
    return $stmt;
}
function gv_id(string $id): bool {
    return preg_match('/^[\w-]{87}\.[\w-]{87}$/D', $id) === 1;
}
function gv_verify(string $id, string $subject, string $sig): bool {
    if (!gv_id($id) || strlen($sig)>112) return false;
    $point = gv_decode(substr($id,0,87));
    if (strlen($point)!==65 || $point[0]!=="\x04") return false;
    $der = hex2bin('3059301306072a8648ce3d020106082a8648ce3d030107034200').$point;
    $pub = "-----BEGIN PUBLIC KEY-----\n".chunk_split(base64_encode($der),64,"\n")."-----END PUBLIC KEY-----\n";
    return @openssl_verify($subject,gv_decode($sig),$pub,OPENSSL_ALGO_SHA256)===1;
}
function gv_lan(string $endpoint): string {
    if (!preg_match('/^((?:192\.168|10\.\d+|172\.(?:1[6-9]|2\d|3[01])|169\.254)\.\d+\.\d+):([1-9]\d{0,4})$/D',$endpoint,$m)) return '';
    return filter_var($m[1], FILTER_VALIDATE_IP,FILTER_FLAG_IPV4) && (int)$m[2] <= 65535 ? $endpoint : '';
}
function gv_open(PDO $db, array $body): array {
    $id = $body['id'] ?? '';
    gv_require(gv_id($id));
    $challenge = !isset($body['nonce']);
    if (!$challenge) {
        $nonce = $body['nonce'];
        gv_require(strlen($nonce)===32 && gv_verify($id,'govorun/2:'.$nonce,$body['proof']??''),401);
        gv_require(gv_query($db,"DELETE FROM govorun_auth WHERE digest=? AND device=? AND purpose='c' AND expires>?",
            [hash('sha256',$nonce),$id,time()])->rowCount()===1,401);
    }
    $value = gv64(random_bytes($challenge ? 24 : 32));
    gv_query($db,'INSERT INTO govorun_auth VALUES (?,?,?,?)',
        [hash('sha256',$value),$id,$challenge?'c':'s',time()+($challenge ? 45 : 3600)]);
    return [($challenge?'nonce':'token')=>$value];
}
function gv_auth(PDO $db, string $token): string {
    $id = gv_query($db,"SELECT device FROM govorun_auth WHERE digest=? AND purpose='s' AND expires>?",
        [hash('sha256',$token),time()])->fetchColumn();
    gv_require(is_string($id),401);
    return $id;
}
function gv_limit(PDO $db, string $key, int $max): void {
    $bucket=hash('sha256',$key.'|'.intdiv(time(),60));
    $suffix=$db->getAttribute(PDO::ATTR_DRIVER_NAME)==='mysql'?'ON DUPLICATE KEY UPDATE hits=hits+1':'ON CONFLICT(bucket) DO UPDATE SET hits=hits+1';
    gv_query($db,'INSERT INTO govorun_limits VALUES (?,1,?) '.$suffix,[$bucket,time()+120]);
    gv_require((int)gv_query($db,'SELECT hits FROM govorun_limits WHERE bucket=?',[$bucket])->fetchColumn() <= $max,429);
}
function gv_rid(string $id): string {
    gv_require((bool)preg_match('/^[\w-]{16,64}~[\w-]{87}\.[\w-]{87}$/D',$id));
    return hash('sha256',$id);
}
function gv_admin(PDO $db, string $rid, string $id): bool {
    return (bool)gv_query($db,'SELECT is_admin FROM govorun_members WHERE rid=? AND device=?',[$rid,$id])->fetchColumn();
}
// The same immutable signed changes are replayed by the KMP clients. Do not trust a posted roster.
function gv_book(PDO $db, string $actor, string $room, array $book, array &$notify): void {
    $rid=gv_rid($room);
    $owner=explode('~',$room)[1];
    gv_require(count($book)>0 && count($book)<=4096 && strlen(gv_json($book))<=2000000);
    $lock=$db->getAttribute(PDO::ATTR_DRIVER_NAME)==='mysql'?' FOR UPDATE':'';
    $raw=gv_query($db,'SELECT book FROM govorun_rooms WHERE rid=?'.$lock,[$rid])->fetchColumn();
    if (!$raw) {
        if (gv_query($db,'SELECT 1 FROM govorun_deleted WHERE rid=?'.$lock,[$rid])->fetchColumn()) return;
        gv_require($actor===$owner,403);
        gv_require((int)gv_query($db,'SELECT COUNT(*) FROM govorun_rooms WHERE owner=?',[$owner])->fetchColumn()<64,429);
    } elseif (!gv_admin($db,$rid,$actor)) {
        return; // A disconnected former administrator can only fetch their revocation.
    }
    $old = $raw ? json_decode($raw,true,64,JSON_THROW_ON_ERROR) : [];
    $all = array_column($old,null,'key');
    $changed=false;
    foreach ($book as $e) {
        gv_require(is_array($e) && ($e['room']??'')===$room && is_int($e['seq']) && $e['seq']>=0);
        $item=[];
        foreach (['room','seq','key','actor','op','target','value','name','groups'] as $field) {
            if (in_array($field,['name','groups'],true) && ($e[$field]??'')==='') continue;
            gv_require($field==='seq' || is_string($e[$field]??null));
            $item[$field]=$e[$field];
        }
        $key=$item['key'];
        gv_require((bool)preg_match('/^[\w-]{1,96}$/D',$key));
        if (isset($all[$key])) {
            gv_require($all[$key]===($item+['sig'=>$e['sig']??'']),403);
            continue;
        }
        gv_require(gv_verify($item['actor'],gv_json($item),$e['sig']??''),403);
        $all[$key]=$item+['sig'=>$e['sig']];
        $changed=true;
    }
    if (!$changed) return;
    gv_require(count($all)<=4096 && strlen(gv_json($all))<=2000000,413);
    $rank=fn($e)=>[$e['seq'],(int)(in_array($e['op'],['deny','remove'],true) || $e['op']==='admin' && $e['value']==='0')];
    usort($all,fn($a,$b)=>($rank($a)<=>$rank($b)) ?: strcmp($a['key'],$b['key']));
    $people=[];
    $stations=[];
    foreach ($all as $n=>$e) {
        if (!$n) {
            gv_require($e['op']==='create' && $e['seq']===0 && $e['actor']===$owner && in_array($e['target'],['empty','film','event'],true),403);
            $people[$owner]=1;
            continue;
        }
        gv_require($e['op']!=='create' && $e['seq']>0,403);
        if (empty($people[$e['actor']])) continue;
        $who=$e['target'];
        if ($e['op']==='add' && gv_id($who) && !isset($people[$who])) $people[$who]=0;
        if (!isset($people[$who])) continue;
        if ($e['op']==='station' && !$people[$who] && in_array($e['value'], ['0','1'], true)) $stations[$who]=true;
        if ($people[$who] && array_sum($people)===1 && $e['value']!=='1') continue;
        if ($e['op']==='admin' && !isset($stations[$who])) $people[$who]=(int)($e['value']==='1');
        if ($e['op']==='remove') unset($people[$who],$stations[$who]);
    }
    gv_require(count($people)<=256,429);
    if ($raw) {
        $notify=array_merge($notify,gv_query($db,'SELECT device FROM govorun_members WHERE rid=?',[$rid])->fetchAll(PDO::FETCH_COLUMN));
        gv_query($db,'UPDATE govorun_rooms SET book=?,updated=? WHERE rid=?',[gv_json($all),time(),$rid]);
        gv_query($db,'DELETE FROM govorun_members WHERE rid=?',[$rid]);
    } else {
        gv_query($db,'INSERT INTO govorun_rooms VALUES (?,?,?,?)',[$rid,$owner,gv_json($all),time()]);
    }
    foreach ($people as $device=>$admin) {
        gv_query($db,'INSERT INTO govorun_members VALUES (?,?,?)',[$rid,$device,$admin]);
        gv_query($db,"UPDATE govorun_requests SET status='approved' WHERE rid=? AND device=? AND status='pending'",[$rid,$device]);
        $notify[]=$device;
    }
}

// The caller authenticates the device and wraps the operation in a transaction.
function gv_delete_project(PDO $db,string $id,string $room): void {
    $rid=gv_rid($room);
    $lock=$db->getAttribute(PDO::ATTR_DRIVER_NAME)==='mysql'?' FOR UPDATE':'';
    gv_require(gv_query($db,'SELECT owner FROM govorun_rooms WHERE rid=?'.$lock,[$rid])->fetchColumn()===$id,403);
    gv_query($db,'INSERT INTO govorun_deleted VALUES (?,?)',[$rid,time()]);
    foreach (['archive','parts','requests','queue','members','rooms'] as $table)
        gv_query($db,"DELETE FROM govorun_$table WHERE rid=?",[$rid]);
}

function gv_preferences(PDO $db,string $id,array $state): array {
    $theme=$state['theme']??'';
    $revision=$state['themeAt']??0;
    if (in_array($theme,['light','dark'],true) && is_int($revision) && $revision>0 && $revision<=4102444800000) {
        $prefix=$db->getAttribute(PDO::ATTR_DRIVER_NAME)==='mysql'?'INSERT IGNORE':'INSERT OR IGNORE';
        gv_query($db,$prefix.' INTO govorun_preferences VALUES (?,?,?)',[$id,$theme,$revision]);
        gv_query($db,'UPDATE govorun_preferences SET body=?,revision=? WHERE device=? AND revision<?',[$theme,$revision,$id,$revision]);
    }
    $r=gv_query($db,'SELECT body,revision FROM govorun_preferences WHERE device=?',[$id])->fetch(PDO::FETCH_ASSOC);
    return ['theme'=>$r['body']??'','themeAt'=>(int)($r['revision']??0)];
}

function gv_exchange(PDO $db,string $id,array $body): array {
    $state=$body['state']??[];
    $archive=($body['archive']??0)===3;
    $lan=$archive?'':gv_lan($body['lan']??'');
    $now=time();
    $notify=$hints=$online=$receive=$accepted=$requests=$books=$scopes=[];
    $decision=$active=$stored='';
    $cancelled=[];
    $waiting=$state['waiting']??null;
    $rooms=$state['rooms']??[];
    if ($waiting) $rooms[]=$waiting['room'];
    gv_require(count($rooms)<=65 && count($state['books']??[])<=64 && count($body['send']??[])<=24);
    $previous=gv_query($db,'SELECT lan,seen FROM govorun_devices WHERE device=?',[$id])->fetch(PDO::FETCH_ASSOC);
    if ($previous) gv_query($db,'UPDATE govorun_devices SET lan=?,seen=? WHERE device=?',[$lan,$now,$id]);
    else gv_query($db,'INSERT INTO govorun_devices VALUES (?,?,?)',[$id,$lan,$now]);
    foreach ($state['books']??[] as $room=>$log) gv_book($db,$id,$room,$log,$notify);
    foreach ($state['rejected']??[] as $r) {
        $rid=gv_rid($r['room']);
        if (!gv_admin($db,$rid,$id)) continue;
        if (gv_query($db,"UPDATE govorun_requests SET status='rejected' WHERE rid=? AND device=? AND ticket=? AND status='pending'",
            [$rid,$r['key'],$r['ticket']])->rowCount()) $notify[]=$r['key'];
    }
    foreach ($state['cancelled']??[] as $cancel) {
        $rid=gv_rid($cancel['room']);
        if (gv_query($db,"UPDATE govorun_requests SET status='cancelled' WHERE rid=? AND device=? AND ticket=? AND status='pending'",[$rid,$id,$cancel['ticket']])->rowCount()) {
            $notify=array_merge($notify,gv_query($db,'SELECT device FROM govorun_members WHERE rid=? AND is_admin=1',[$rid])->fetchAll(PDO::FETCH_COLUMN));
        }
        $cancelled[]=$cancel['ticket'];
    }
    foreach (array_unique($rooms) as $room) {
        $rid=gv_rid($room);
        $raw=gv_query($db,'SELECT book FROM govorun_rooms WHERE rid=?',[$rid])->fetchColumn();
        if (!$raw) continue;
        $members=gv_query($db,'SELECT device,is_admin FROM govorun_members WHERE rid=?',[$rid])->fetchAll(PDO::FETCH_KEY_PAIR);
        if (!isset($members[$id])) {
            if (($waiting['room']??'')===$room) {
                $ticket=$waiting['ticket'];
                $name=trim($waiting['name']);
                gv_require((bool)preg_match('/^[\w-]{1,96}$/D',$ticket) && preg_match('/^.{1,100}$/usD',$name));
                $status=gv_query($db,'SELECT status FROM govorun_requests WHERE rid=? AND device=? AND ticket=?',[$rid,$id,$ticket])->fetchColumn();
                if (!$status) {
                    gv_limit($db,'join:'.$id,12);
                    gv_query($db,"UPDATE govorun_requests SET status='cancelled' WHERE rid=? AND device=? AND status='pending'",[$rid,$id]);
                    gv_query($db,"INSERT INTO govorun_requests VALUES (?,?,?,?,'pending',?)",[$rid,$id,$ticket,$name,$now]);
                    $notify=array_merge($notify,array_keys(array_filter($members)));
                } elseif ($status!=='pending') $decision=$ticket;
                if (!$status || $status==='pending') $stored=$ticket;
            }
            // Give a removed participant only the history up to removal.
            $history=json_decode($raw,true);
            foreach (array_reverse($history,true) as $k=>$e) {
                if ($e['op']==='remove' && $e['target']===$id) { $books[$room]=array_slice($history,0,$k+1); break; }
            }
            continue;
        }
        if (($state['active']??'')===$room) $active=$rid;
        $scopes[$rid]=$members;
        if (($state['versions'][$room]??'')!==hash('sha256',$raw)) $books[$room]=json_decode($raw,true);
        if ($members[$id]) {
            $rows=gv_query($db,"SELECT device,ticket,label,status,created FROM govorun_requests WHERE rid=? AND status IN ('pending','cancelled') ORDER BY (status='pending') DESC, created DESC LIMIT 256",[$rid]);
            foreach ($rows as $r) $requests[]=['room'=>$room,'key'=>$r['device'],'ticket'=>$r['ticket'],'name'=>$r['label'],'status'=>$r['status'],'at'=>1000*(int)$r['created']];
        }
        if ($archive) continue;
        $rows=gv_query($db,'SELECT d.device,d.lan FROM govorun_members m JOIN govorun_devices d ON d.device=m.device WHERE m.rid=? AND d.seen>? AND d.device<>?',[$rid,$now-90,$id]);
        foreach ($rows as $r) {
            $peer=$r['device'];
            $online[$peer]=true;
            if ($r['lan']!=='') $hints[$peer]=$r['lan'];
            if (!$previous || $previous['lan']!==$lan || $previous['seen']<=$now-90) $notify[]=$peer;
        }
    }
    $sequence=(int)floor(microtime(true)*1000000);
    foreach ($body['send']??[] as $f) {
        $rid=gv_rid($f['room']);
        $to=$f['to'];
        if ($id===$to || !isset($scopes[$rid][$to])) continue;
        gv_require((bool)preg_match('/^[\w-]{1,96}$/D',$f['id']) && strlen($f['body'])<3000000 && preg_match('/^[a-zA-Z0-9_-]+$/D',$f['body']));
        $prefix=$db->getAttribute(PDO::ATTR_DRIVER_NAME)==='mysql'?'INSERT IGNORE':'INSERT OR IGNORE';
        if ($archive) {
            $file=$f['file']??'';
            gv_require((bool)preg_match('/^[a-zA-Z0-9_-]{0,96}$/D',$file));
            gv_query($db,$prefix.' INTO govorun_archive (recipient,sender,rid,frame,body,attachment,ordinal) VALUES (?,?,?,?,?,?,?)',
                [$to,$id,$rid,$f['id'],$f['body'],$file,$sequence++]);
            if(gv_query($db,'SELECT 1 FROM govorun_archive WHERE recipient=? AND sender=? AND rid=? AND frame=?',
                [$to,$id,$rid,$f['id']])->fetchColumn()) $accepted[]=$f['id'];
            continue;
        }
        if (gv_query($db,$prefix.' INTO govorun_queue (recipient,sender,rid,frame,body,expires,ordinal) VALUES (?,?,?,?,?,?,?)',[$to,$id,$rid,$f['id'],$f['body'],$now+30,$sequence++])->rowCount()) $notify[]=$to;
        $accepted[]=$f['id'];
    }
    if($archive) {
        foreach(array_slice($body['ack']??[],0,64) as $key)
            gv_query($db,'UPDATE govorun_archive SET delivered=1 WHERE recipient=? AND frame=?',[$id,$key]);
        $rows=gv_query($db,'SELECT q.sender,q.frame,q.body FROM govorun_archive q
            JOIN govorun_members a ON a.rid=q.rid AND a.device=q.sender
            JOIN govorun_members b ON b.rid=q.rid AND b.device=q.recipient
            WHERE q.recipient=? AND q.delivered=0 ORDER BY q.ordinal LIMIT 32',[$id]);
    } else {
    foreach (array_slice($body['ack']??[],0,64) as $key) gv_query($db,"UPDATE govorun_queue SET body='' WHERE recipient=? AND frame=?",[$id,$key]);
    $rows=gv_query($db,"SELECT q.sender,q.frame,q.body,q.rid FROM govorun_queue q JOIN govorun_members a ON q.rid=a.rid AND q.sender=a.device JOIN govorun_members b ON q.rid=b.rid AND b.device=q.recipient WHERE q.recipient=? AND q.expires>? AND q.body<>'' ORDER BY q.ordinal LIMIT 32",[$id,$now]);
    }
    $size=0;
    foreach ($rows as $r) {
        if (($size+=strlen($r['body']))>6000000) break;
        $receive[]=['id'=>$r['frame'],'from'=>$r['sender'],'body'=>$r['body']];
    }
    $wake=array_values(array_unique(array_diff($notify,[$id])));
    return ($archive?gv_preferences($db,$id,$state):[]) + ['stored'=>$stored,'cancelled'=>$cancelled,'online'=>array_keys($online),'hints'=>$hints,'books'=>(object)$books,'requests'=>$requests,'decision'=>$decision,
        'accepted'=>$accepted,'receive'=>$receive,'ice'=>['urls'=>[],'user'=>'','credential'=>''],
        'wake'=>array_map(fn($v)=>hash('sha256',$v),$wake),'scope'=>$active];
}

// Ciphertext is stored once per sender and attachment. Authorisation is checked on every read.
function gv_part(PDO $db,string $id,array $body): array {
    $rid=gv_rid($body['room']);
    $sender=$body['sender'];
    $file=$body['file'];
    $part=$body['part'];
    gv_require(gv_id($sender) && preg_match('/^[a-zA-Z0-9_-]{1,96}$/D',$file) &&
        is_int($part) && $part>=0 && $part<65536);
    gv_require((bool)gv_query($db,'SELECT 1 FROM govorun_members WHERE rid=? AND device=?',[$rid,$id])->fetchColumn(),403);
    $params=[$rid,$sender,$file,$part];
    if (isset($body['body'])) {
        gv_require($id===$sender,403);
        $total=$body['total'];
        gv_require(is_int($total) && $total>$part && $total<=65536 && strlen($body['body'])<=380000 &&
            preg_match('/^[a-zA-Z0-9_-]+$/D',$body['body']));
        $prefix=$db->getAttribute(PDO::ATTR_DRIVER_NAME)==='mysql'?'INSERT IGNORE':'INSERT OR IGNORE';
        gv_query($db,$prefix.' INTO govorun_parts (rid,sender,attachment,part,total,body) VALUES (?,?,?,?,?,?)',
            [...$params,$total,$body['body']]);
        return ['stored'=>$part];
    }
    if ($id!==$sender) gv_require((bool)gv_query($db,
        'SELECT 1 FROM govorun_archive WHERE rid=? AND sender=? AND attachment=? AND recipient=?',
        [$rid,$sender,$file,$id])->fetchColumn(),403);
    $row=gv_query($db,'SELECT total,body FROM govorun_parts WHERE rid=? AND sender=? AND attachment=? AND part=?',
        $params)->fetch(PDO::FETCH_ASSOC);
    return $row ? ['total'=>(int)$row['total'],'body'=>$row['body']] : ['pending'=>true];
}
