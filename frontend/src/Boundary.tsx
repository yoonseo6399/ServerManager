import {Component,type ReactNode} from 'react';
/** A part that cannot be drawn is replaced by a message. Without this, one unexpected answer empties the whole page. */
export class Boundary extends Component<{label:string;children:ReactNode},{error:string|null}>{
 state:{error:string|null}={error:null};
 static getDerivedStateFromError(error:unknown){return {error:(error as Error)?.message||'알 수 없는 오류'};}
 render(){
  if(this.state.error===null)return this.props.children;
  return <div role="alert" className="alert error-banner">{this.props.label} 화면을 표시하지 못했습니다. {this.state.error}<button onClick={()=>this.setState({error:null})}>다시 표시</button></div>;
 }
}
